package com.iotmining.services.dms.services;

import com.iotmining.services.dms.support.CameraIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The ingestion service's Redis entries {@code hardware_to_uuid::<hardware id>} are
 * deleted after every committed change of a mapping, and its copy of a device,
 * {@code device:<device id>}, after the device moved to another tenant or was
 * deleted; each once more shortly after.
 */
class HardwareIdCacheTest extends CameraIntegrationTest {

    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);
    private static final Duration SECOND_DELETE = Duration.ofSeconds(1);

    @DynamicPropertySource
    static void redis(DynamicPropertyRegistry registry) {
        REDIS.start();
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("dms.identity-cache.second-delete-after", SECOND_DELETE::toString);
    }

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private PlatformTransactionManager transactions;

    @Autowired
    private HardwareIdCache cache;

    private final UUID tenant = UUID.randomUUID();
    private final String admin = token(tenant, "ROLE_ADMIN");

    /** The deletes that the set-up of a test caused are over. */
    private static void settled() throws InterruptedException {
        Thread.sleep(SECOND_DELETE.plusMillis(500).toMillis());
    }

    /** What the ingestion service writes after it found the device in the database. */
    private String cached(String hardwareId, UUID deviceId) {
        String key = "hardware_to_uuid::" + hardwareId;
        redis.opsForValue().set(key, "\"" + deviceId + "\"", Duration.ofHours(24));
        return key;
    }

    /** The ingestion service's copy of a device, as it writes it after a database lookup. */
    private String cachedDevice(UUID deviceId, UUID tenantId) {
        String key = "device:" + deviceId;
        redis.opsForHash().putAll(key, Map.of("tenantId", tenantId.toString(), "enabled", "true"));
        redis.expire(key, Duration.ofHours(1));
        return key;
    }

    private Answer move(UUID deviceId, UUID newTenant) {
        return call("POST", "/api/v1/devices", token(tenant, "ROLE_SUPER_ADMIN"),
                Map.of("deviceId", deviceId, "tenantId", newTenant, "deviceName", "moved"));
    }

    private static boolean within(Duration limit, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + limit.toNanos();
        while (System.nanoTime() < end) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(25);
        }
        return condition.getAsBoolean();
    }

    private boolean gone(String key) {
        return !Boolean.TRUE.equals(redis.hasKey(key));
    }

    private void assertDeleted(String... keys) throws InterruptedException {
        for (String key : keys) {
            assertThat(within(Duration.ofSeconds(5), () -> gone(key))).as(key).isTrue();
        }
    }

    private Answer putIdentity(UUID deviceId, String hardwareId) {
        return call("PUT", "/api/v1/devices/" + deviceId + "/identity", admin,
                Map.of("hardwareId", hardwareId, "identityType", "SN"));
    }

    @Test
    void aReplacedMappingIsDeletedTogetherWithTheNewId() throws Exception {
        UUID device = savedDevice(tenant, "pump").getDeviceId();
        String old = unique("HW");
        String replacement = unique("HW");
        assertThat(putIdentity(device, old).status()).isEqualTo(200);
        String oldKey = cached(old, device);
        String replacementKey = cached(replacement, UUID.randomUUID());

        assertThat(putIdentity(device, replacement).status()).isEqualTo(200);

        assertDeleted(oldKey, replacementKey);
    }

    @Test
    void aCameraWithANewFirmwareIdDeletesTheOldEntry() throws Exception {
        Map<String, Object> camera = camera();
        UUID device = platformId(call("POST", CAMERAS, admin, camera));
        String oldKey = cached((String) camera.get("firmwareId"), device);

        assertThat(call("PUT", streaming(device), admin, with(camera, "firmwareId", unique("cam"))).status())
                .isEqualTo(200);

        assertDeleted(oldKey);
    }

    @Test
    void deletingTheDeviceDeletesTheEntriesOfAllItsMappings() throws Exception {
        UUID device = savedDevice(tenant, "pump").getDeviceId();
        String first = unique("HW");
        String second = unique("HW");
        putIdentity(device, first);
        putIdentity(device, second);
        String firstKey = cached(first, device);
        String secondKey = cached(second, device);

        assertThat(call("DELETE", "/api/v1/devices/" + device, token(tenant, "ROLE_SUPER_ADMIN"), null).status())
                .isEqualTo(204);

        assertDeleted(firstKey, secondKey);
    }

    @Test
    void movingTheDeviceDeletesTheEntriesOfItsMappings() throws Exception {
        UUID device = savedDevice(tenant, "pump").getDeviceId();
        String hardwareId = unique("HW");
        putIdentity(device, hardwareId);
        String key = cached(hardwareId, device);

        assertThat(call("POST", "/api/v1/devices", token(tenant, "ROLE_SUPER_ADMIN"),
                Map.of("deviceId", device, "tenantId", UUID.randomUUID(), "deviceName", "moved")).status())
                .isEqualTo(201);

        assertDeleted(key);
    }

    @Test
    void aFormerIdTakenUpByAnotherDeviceIsDeleted() throws Exception {
        Map<String, Object> camera = camera();
        UUID old = platformId(call("POST", CAMERAS, admin, camera));
        call("PUT", streaming(old), admin, with(camera, "firmwareId", unique("cam")));
        String key = cached((String) camera.get("firmwareId"), old);

        assertThat(call("POST", CAMERAS, token(UUID.randomUUID(), "ROLE_ADMIN"),
                with(camera(), "firmwareId", camera.get("firmwareId"))).status()).isEqualTo(201);

        assertDeleted(key);
    }

    /** A reader that fetched the old mapping just before the commit can write it back once more. */
    @Test
    void anEntryWrittenBackRightAfterTheChangeIsDeletedAgain() throws Exception {
        UUID device = savedDevice(tenant, "pump").getDeviceId();
        String old = unique("HW");
        putIdentity(device, old);
        settled();
        String key = cached(old, device);

        putIdentity(device, unique("HW"));
        assertDeleted(key);
        cached(old, device);

        assertThat(within(SECOND_DELETE.multipliedBy(4), () -> gone(key))).isTrue();
    }

    /** The new firmware id is free, but the pair is not: the whole change is rolled back. */
    @Test
    void nothingIsDeletedForAChangeThatIsRolledBack() throws Exception {
        Map<String, Object> camera = camera();
        UUID device = platformId(call("POST", CAMERAS, admin, camera));
        Map<String, Object> other = camera();
        call("POST", CAMERAS, admin, other);
        settled();
        String key = cached((String) camera.get("firmwareId"), device);

        Answer refused = call("PUT", streaming(device), admin, with(with(with(camera, "firmwareId", unique("cam")),
                "groupId", other.get("groupId")), "nodeId", other.get("nodeId")));

        assertThat(refused.status()).as(refused.body()).isEqualTo(409);
        Thread.sleep(SECOND_DELETE.multipliedBy(2).toMillis());
        assertThat(redis.opsForValue().get(key)).isEqualTo("\"" + device + "\"");
    }

    @Test
    void keysCoverTheTrimmedIdToo() {
        assertThat(HardwareIdCache.keys(List.of(" IMEI-1 ", "IMEI-2", " ")))
                .containsExactly("hardware_to_uuid:: IMEI-1 ", "hardware_to_uuid::IMEI-1", "hardware_to_uuid::IMEI-2");
    }

    @Test
    void keysCoverTheIdAsTheIngestionServiceTrimsIt() {
        assertThat(HardwareIdCache.keys(List.of("\u00A0IMEI-3\u0085", "\u3000\u000BIMEI 4\u2028\u202F")))
                .containsExactly("hardware_to_uuid::\u00A0IMEI-3\u0085", "hardware_to_uuid::IMEI-3",
                        "hardware_to_uuid::\u3000\u000BIMEI 4\u2028\u202F", "hardware_to_uuid::IMEI 4\u2028\u202F",
                        "hardware_to_uuid::IMEI 4");
    }

    /** Unicode white space: what the ingestion service removes from both ends of an id, and nothing else. */
    @Test
    void theIngestionTrimRemovesExactlyUnicodeWhiteSpace() {
        Set<Integer> whiteSpace = new HashSet<>(List.of(0x20, 0x85, 0xA0, 0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000));
        IntStream.rangeClosed(0x09, 0x0D).forEach(whiteSpace::add);
        IntStream.rangeClosed(0x2000, 0x200A).forEach(whiteSpace::add);

        for (int c = 0; c <= 0xFFFF; c++) {
            String padded = (char) c + "id" + (char) c;
            String expected = whiteSpace.contains(c) ? "id" : padded;
            assertThat(HardwareIdCache.trimLikeIngestion(padded)).as("U+%04X", c).isEqualTo(expected);
        }
    }

    @Test
    void theDeviceKeyIsTheLowerCaseId() {
        UUID device = UUID.fromString("0A1B2C3D-4E5F-4A6B-8C7D-9E0FA1B2C3D4");

        assertThat(HardwareIdCache.deviceKey(device)).isEqualTo("device:0a1b2c3d-4e5f-4a6b-8c7d-9e0fa1b2c3d4");
    }

    @Test
    void movingTheDeviceDeletesItsCopy() throws Exception {
        UUID device = savedDevice(tenant, "pump").getDeviceId();
        String key = cachedDevice(device, tenant);

        assertThat(move(device, UUID.randomUUID()).status()).isEqualTo(201);

        assertDeleted(key);
    }

    @Test
    void deletingTheDeviceDeletesItsCopy() throws Exception {
        UUID device = savedDevice(tenant, "pump").getDeviceId();
        String key = cachedDevice(device, tenant);

        assertThat(call("DELETE", "/api/v1/devices/" + device, token(tenant, "ROLE_SUPER_ADMIN"), null).status())
                .isEqualTo(204);

        assertDeleted(key);
    }

    @Test
    void aCopyWrittenBackRightAfterTheMoveIsDeletedAgain() throws Exception {
        UUID device = savedDevice(tenant, "pump").getDeviceId();
        String key = cachedDevice(device, tenant);

        move(device, UUID.randomUUID());
        assertDeleted(key);
        cachedDevice(device, tenant);

        assertThat(within(SECOND_DELETE.multipliedBy(4), () -> gone(key))).isTrue();
    }

    @Test
    void aSaveWithinTheTenantKeepsTheCopy() throws Exception {
        UUID device = savedDevice(tenant, "pump").getDeviceId();
        settled();
        String key = cachedDevice(device, tenant);

        assertThat(move(device, tenant).status()).isEqualTo(201);

        Thread.sleep(SECOND_DELETE.multipliedBy(2).toMillis());
        assertThat(redis.hasKey(key)).isTrue();
    }

    @Test
    void aRefusedMoveKeepsTheCopy() throws Exception {
        UUID device = platformId(call("POST", CAMERAS, admin, camera()));
        settled();
        String key = cachedDevice(device, tenant);

        assertThat(move(device, UUID.randomUUID()).status()).isEqualTo(409);

        Thread.sleep(SECOND_DELETE.multipliedBy(2).toMillis());
        assertThat(redis.opsForHash().get(key, "tenantId")).isEqualTo(tenant.toString());
    }

    @Test
    void aRolledBackChangeKeepsTheCopy() throws Exception {
        UUID device = UUID.randomUUID();
        String key = cachedDevice(device, tenant);

        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            cache.evictDeviceAfterCommit(device);
            status.setRollbackOnly();
        });

        Thread.sleep(SECOND_DELETE.multipliedBy(2).toMillis());
        assertThat(redis.hasKey(key)).isTrue();
    }
}
