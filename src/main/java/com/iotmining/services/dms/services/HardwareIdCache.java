package com.iotmining.services.dms.services;

import com.iotmining.services.dms.utils.LogFingerprint;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * The ingestion service remembers which device a hardware id belongs to, in Redis
 * under {@code hardware_to_uuid::<hardware id>}, and keeps a copy of each device
 * with its tenant under {@code device:<device id>}. When a mapping changes, or a
 * device moves to another tenant or is deleted, the entries concerned are deleted
 * once the change is committed, and once more a moment later, for a reader that
 * fetched the old values just before the commit. This service never writes them.
 *
 * <p>Redis being unavailable never fails a change. A failed delete is tried again
 * twice, by default 10 and 30 seconds after the first attempt. Every failed attempt
 * is counted in {@code dms.identity.cache.deletes{result="failed"}}; a delete that is
 * given up, or that does not fit in the queue of waiting deletes, in
 * {@code result="dropped"}. Those entries expire on their own. Hardware ids are
 * logged as fingerprints only.
 */
@Slf4j
@Component
public class HardwareIdCache implements DisposableBean {

    static final String KEY_PREFIX = "hardware_to_uuid::";
    static final String DEVICE_PREFIX = "device:";

    private final StringRedisTemplate redis;
    private final Duration secondDeleteAfter;
    private final List<Duration> retryAfter;
    private final int maxWaiting;
    private final AtomicInteger waiting = new AtomicInteger();
    private final ScheduledExecutorService deletes;
    private final Counter done;
    private final Counter failed;
    private final Counter dropped;

    /**
     * @param retryAfter the waits before the second and the third attempt
     * @param maxWaiting deletes that may wait or run at the same time; more are dropped
     */
    public HardwareIdCache(StringRedisTemplate redis,
                           MeterRegistry meters,
                           @Value("${dms.identity-cache.second-delete-after:2s}") Duration secondDeleteAfter,
                           @Value("${dms.identity-cache.retry-after:10s,20s}") List<Duration> retryAfter,
                           @Value("${dms.identity-cache.max-waiting:10000}") int maxWaiting) {
        this.redis = redis;
        this.secondDeleteAfter = secondDeleteAfter;
        this.retryAfter = List.copyOf(retryAfter);
        this.maxWaiting = maxWaiting;
        this.deletes = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "hardware-id-cache");
            thread.setDaemon(true);
            return thread;
        });
        this.done = counter(meters, "ok");
        this.failed = counter(meters, "failed");
        this.dropped = counter(meters, "dropped");
    }

    private static Counter counter(MeterRegistry meters, String result) {
        return Counter.builder("dms.identity.cache.deletes")
                .description("Deletes of hardware id entries in Redis")
                .tag("result", result)
                .register(meters);
    }

    /** Deletes the entries after the current transaction commits, or now without one. Nothing if it rolls back. */
    public void evictAfterCommit(Collection<String> hardwareIds) {
        deleteAfterCommit(keys(hardwareIds));
    }

    /** The ingestion service's copy of the device; the same rules as {@link #evictAfterCommit}. */
    public void evictDeviceAfterCommit(UUID deviceId) {
        deleteAfterCommit(Set.of(deviceKey(deviceId)));
    }

    /** The id in its usual lower-case form: the only form the ingestion service finds in the database. */
    static String deviceKey(UUID deviceId) {
        return DEVICE_PREFIX + deviceId.toString().toLowerCase(Locale.ROOT);
    }

    private void deleteAfterCommit(Set<String> keys) {
        if (keys.isEmpty()) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    schedule(keys);
                }
            });
        } else {
            schedule(keys);
        }
    }

    /** The ingestion service trims the id before it builds the key, so the trimmed forms are deleted too. */
    static Set<String> keys(Collection<String> hardwareIds) {
        Set<String> keys = new LinkedHashSet<>();
        for (String hardwareId : hardwareIds) {
            if (hardwareId == null || hardwareId.isBlank()) {
                continue;
            }
            for (String form : new String[]{hardwareId, hardwareId.strip(), trimLikeIngestion(hardwareId)}) {
                if (!form.isEmpty()) {
                    keys.add(KEY_PREFIX + form);
                }
            }
        }
        return keys;
    }

    /**
     * The trim of the ingestion service: Unicode white space at both ends, which
     * includes U+0085 and U+00A0, unlike {@link String#strip()}.
     */
    static String trimLikeIngestion(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isIngestionSpace(value.charAt(start))) {
            start++;
        }
        while (end > start && isIngestionSpace(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(start, end);
    }

    private static boolean isIngestionSpace(char c) {
        return Character.isSpaceChar(c) || (c >= '\t' && c <= '\r') || c == '\u0085';
    }

    private void schedule(Set<String> keys) {
        submit(keys, 1, Duration.ZERO);
        submit(keys, 1, secondDeleteAfter);
    }

    private void submit(Set<String> keys, int attempt, Duration delay) {
        if (waiting.incrementAndGet() > maxWaiting) {
            waiting.decrementAndGet();
            drop(keys, "too many deletes waiting");
            return;
        }
        try {
            deletes.schedule(() -> attempt(keys, attempt), delay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            // Only while the service shuts down.
            waiting.decrementAndGet();
            drop(keys, "the service is stopping");
        }
    }

    private void attempt(Set<String> keys, int attempt) {
        boolean deleted = false;
        try {
            redis.delete(keys);
            deleted = true;
            done.increment();
            log.debug("[IdentityCache] Deleted {}", describe(keys));
        } catch (RuntimeException e) {
            failed.increment();
            log.warn("[IdentityCache] Redis delete failed for {} (attempt {} of {}): {}",
                    describe(keys), attempt, retryAfter.size() + 1, e.toString());
        } finally {
            waiting.decrementAndGet();
        }
        if (!deleted) {
            if (attempt <= retryAfter.size()) {
                submit(keys, attempt + 1, retryAfter.get(attempt - 1));
            } else {
                drop(keys, "no attempt left");
            }
        }
    }

    private void drop(Set<String> keys, String reason) {
        dropped.increment();
        log.warn("[IdentityCache] Delete of {} dropped, {}; the entries expire on their own", describe(keys), reason);
    }

    /** The keys for the log: hardware ids as fingerprints, device ids as they are. */
    static String describe(Collection<String> keys) {
        return keys.stream()
                .map(key -> key.startsWith(KEY_PREFIX)
                        ? KEY_PREFIX + LogFingerprint.of(key.substring(KEY_PREFIX.length()))
                        : key)
                .collect(Collectors.joining(", ", "[", "]"));
    }

    @Override
    public void destroy() throws InterruptedException {
        // Deletes that are already scheduled still run, for a few seconds at most.
        deletes.shutdown();
        if (!deletes.awaitTermination(secondDeleteAfter.toMillis() + 5000, TimeUnit.MILLISECONDS)) {
            int left = deletes.shutdownNow().size();
            if (left > 0) {
                dropped.increment(left);
                log.warn("[IdentityCache] {} deletes dropped at shutdown; the entries expire on their own", left);
            }
        }
    }
}
