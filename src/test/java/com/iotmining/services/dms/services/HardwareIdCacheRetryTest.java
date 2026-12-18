package com.iotmining.services.dms.services;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A failed delete is tried three times; deletes that cannot be done are dropped and counted. */
class HardwareIdCacheRetryTest {

    private static final Duration SECOND_DELETE = Duration.ofMillis(300);

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private HardwareIdCache cache;

    private HardwareIdCache cache(int maxWaiting) {
        cache = new HardwareIdCache(redis, meters, SECOND_DELETE,
                List.of(Duration.ofMillis(50), Duration.ofMillis(100)), maxWaiting);
        return cache;
    }

    @AfterEach
    void stop() throws InterruptedException {
        if (cache != null) {
            cache.destroy();
        }
    }

    private double deletes(String result) {
        return meters.get("dms.identity.cache.deletes").tag("result", result).counter().count();
    }

    private static boolean within(Duration limit, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + limit.toNanos();
        while (System.nanoTime() < end) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    @Test
    void eachDeleteIsTriedThreeTimesAndThenDropped() throws Exception {
        when(redis.delete(anyCollection())).thenThrow(new RedisConnectionFailureException("unavailable"));

        cache(100).evictAfterCommit(List.of("HW-1"));

        // The delete at once and the one shortly after.
        assertThat(within(Duration.ofSeconds(5), () -> deletes("dropped") == 2)).isTrue();
        assertThat(deletes("failed")).isEqualTo(6);
        assertThat(deletes("ok")).isZero();
        verify(redis, times(6)).delete(anyCollection());
    }

    @Test
    void aDeleteThatWorksOnTheSecondAttemptIsDone() throws Exception {
        when(redis.delete(anyCollection()))
                .thenThrow(new RedisConnectionFailureException("unavailable"))
                .thenReturn(1L);

        cache(100).evictAfterCommit(List.of("HW-1"));

        assertThat(within(Duration.ofSeconds(5), () -> deletes("ok") == 2)).isTrue();
        assertThat(deletes("failed")).isEqualTo(1);
        assertThat(deletes("dropped")).isZero();
    }

    @Test
    void deletesBeyondTheLimitAreDroppedWithoutHoldingUpTheChange() throws Exception {
        CountDownLatch slowRedis = new CountDownLatch(1);
        when(redis.delete(anyCollection())).thenAnswer(invocation -> {
            slowRedis.await();
            return 1L;
        });
        HardwareIdCache limited = cache(2);

        limited.evictAfterCommit(List.of("HW-1"));
        limited.evictDeviceAfterCommit(java.util.UUID.randomUUID());

        assertThat(deletes("dropped")).isEqualTo(2);
        slowRedis.countDown();
        assertThat(within(Duration.ofSeconds(5), () -> deletes("ok") == 2)).isTrue();
        assertThat(deletes("failed")).isZero();
    }

    @Test
    void logsShowHardwareIdsAsFingerprints() {
        String described = HardwareIdCache.describe(List.of("hardware_to_uuid::IMEI-1", "device:abc"));

        assertThat(described).doesNotContain("IMEI-1").contains("device:abc")
                .matches("\\[hardware_to_uuid::#[0-9a-f]{8}, device:abc]");
        assertThat(HardwareIdCache.describe(List.of("hardware_to_uuid::IMEI-1"))).isEqualTo(
                HardwareIdCache.describe(List.of("hardware_to_uuid::IMEI-1")));
    }
}
