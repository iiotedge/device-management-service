package com.iotmining.services.dms.controller;

import com.iotmining.services.dms.support.CameraIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** Which hardware ids and pairs a camera can take, and what is left of the ones it gave up. */
@ExtendWith(OutputCaptureExtension.class)
class CameraClaimsTest extends CameraIntegrationTest {

    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();
    private final String adminA = token(a, "ROLE_ADMIN");
    private final String adminB = token(b, "ROLE_ADMIN");
    private final String superAdmin = token(UUID.randomUUID(), "ROLE_SUPER_ADMIN");

    private int rows(UUID deviceId) {
        return count("select count(*) from device_identity where device_id = ?", deviceId);
    }

    private String activeHardwareId(UUID deviceId) {
        List<String> active = jdbc.queryForList(
                "select hardware_id from device_identity where device_id = ? and is_active", String.class, deviceId);
        assertThat(active).as("active mappings of %s", deviceId).hasSizeLessThanOrEqualTo(1);
        return active.isEmpty() ? null : active.get(0);
    }

    private void assertStatus(Answer answer, int status) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(status);
    }

    // ----- former mappings -------------------------------------------------

    @Test
    void formerMappingsOfAnotherTenantDoNotBlockAClaim() {
        Map<String, Object> previous = with(camera(), "commandToken", "previous-token");
        UUID previousDevice = platformId(call("POST", CAMERAS, adminB, previous));
        List<String> given = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String firmwareId = unique("cam-given");
            given.add(firmwareId);
            call("PUT", streaming(previousDevice), adminB, with(previous, "firmwareId", firmwareId));
        }
        String kept = unique("cam-final");
        call("PUT", streaming(previousDevice), adminB, with(previous, "firmwareId", kept));

        Answer owner = call("POST", CAMERAS, adminA, with(camera(), "firmwareId", given.get(19)));

        assertStatus(owner, 201);
        assertThat(activeHardwareId(platformId(owner))).isEqualTo(given.get(19));
        assertThat(activeHardwareId(previousDevice)).isEqualTo(kept);
        assertStatus(call("POST", CAMERAS, adminA, with(camera(), "firmwareId", given.get(3))), 201);
        assertThat(count("select count(*) from device_identity where hardware_id = ?", given.get(3))).isEqualTo(1);
    }

    @Test
    void aDeviceKeepsItsFiveMostRecentFormerMappings() {
        Map<String, Object> camera = camera();
        UUID device = platformId(call("POST", CAMERAS, adminA, camera));
        List<String> used = new ArrayList<>(List.of((String) camera.get("firmwareId")));
        for (int i = 0; i < 21; i++) {
            String firmwareId = unique("cam");
            used.add(firmwareId);
            assertStatus(call("PUT", streaming(device), adminA, with(camera, "firmwareId", firmwareId)), 200);
        }

        assertThat(rows(device)).isEqualTo(6);
        assertThat(activeHardwareId(device)).isEqualTo(used.get(21));
        assertThat(jdbc.queryForList("select hardware_id from device_identity where device_id = ? and not is_active",
                String.class, device)).containsExactlyInAnyOrderElementsOf(used.subList(16, 21));
    }

    @Test
    void theIdentityEndpointKeepsFiveFormerMappingsAndCanSwitchBack() {
        UUID device = savedDevice(a, "pump").getDeviceId();
        String first = unique("HW");
        for (String hardwareId : new String[]{first, unique("HW"), first}) {
            assertStatus(call("PUT", "/api/v1/devices/" + device + "/identity", adminA,
                    Map.of("hardwareId", hardwareId, "identityType", "SN")), 200);
        }
        assertThat(activeHardwareId(device)).isEqualTo(first);

        for (int i = 0; i < 10; i++) {
            call("PUT", "/api/v1/devices/" + device + "/identity", adminA,
                    Map.of("hardwareId", unique("HW"), "identityType", "SN"));
        }
        assertThat(rows(device)).isEqualTo(6);
    }

    @Test
    void aConflictNamesTheHolderInTheLogOnly(CapturedOutput output) {
        Map<String, Object> camera = camera();
        UUID holder = platformId(call("POST", CAMERAS, adminA, camera));

        Answer firmwareId = call("POST", CAMERAS, adminB, with(camera(), "firmwareId", camera.get("firmwareId")));
        Answer pair = call("POST", CAMERAS, adminB, with(camera, "firmwareId", unique("cam")));
        UUID plain = savedDevice(b, "plain").getDeviceId();
        Answer attach = call("PUT", streaming(plain), adminB, with(camera(), "firmwareId", camera.get("firmwareId")));

        for (Answer answer : new Answer[]{firmwareId, pair, attach}) {
            assertStatus(answer, 409);
            assertThat(answer.body()).doesNotContain(holder.toString());
        }
        assertThat(output.getOut()).contains("heldBy=" + holder);
    }

    // ----- a new record needs its token first ---------------------------------

    /** Without a token, an existing device without a record learns nothing about the ids it names. */
    @Test
    void attachingWithoutATokenChecksTheTokenBeforeTheIds() {
        Map<String, Object> other = camera();
        call("POST", CAMERAS, adminA, other);
        UUID plain = savedDevice(b, "plain").getDeviceId();
        Map<String, Object> request = with(camera(), "commandToken", null);

        for (Map<String, Object> probe : List.of(
                with(request, "firmwareId", other.get("firmwareId")),
                with(with(request, "groupId", other.get("groupId")), "nodeId", other.get("nodeId")),
                request)) {
            Answer answer = call("PUT", streaming(plain), adminB, probe);
            assertStatus(answer, 422);
            assertThat(tree(answer).at("/errors/0/pointer").asText()).isEqualTo("/commandToken");
        }
        assertThat(rows(plain)).isZero();
        assertThat(count("select count(*) from camera_streaming where device_id = ?", plain)).isZero();
    }

    // ----- LAN playback paths -------------------------------------------------

    @Test
    void lanPathsAreRelativeSegments() {
        for (String path : new String[]{"//other-host/whep", "/live", "live/", "a//b"}) {
            Answer answer = call("POST", CAMERAS, adminA, with(camera(), "lanWhep",
                    Map.of("host", "camera-1.local", "port", 8889, "paths", Map.of("main", path))));
            assertStatus(answer, 422);
            assertThat(tree(answer).at("/errors/0/pointer").asText()).isEqualTo("/lanWhep/paths/main");
        }
        assertStatus(call("POST", CAMERAS, adminA, with(camera(), "lanWhep",
                Map.of("host", "localhost.local", "port", 8889))), 422);
        assertStatus(call("POST", CAMERAS, adminA, with(camera(), "lanWhep",
                Map.of("host", "camera-1.local", "port", 8889, "paths", Map.of("main", "cam/live")))), 201);
    }

    // ----- deleting a device while its former id is taken up -------------------

    /** A new camera takes up a former id of a device that is deleted at the same moment. */
    @Test
    void deletingADeviceNeverTakesTheNewCamerasMapping() throws Exception {
        for (int round = 0; round < 30; round++) {
            Map<String, Object> first = camera();
            UUID old = platformId(call("POST", CAMERAS, adminA, first));
            call("PUT", streaming(old), adminA, with(first, "firmwareId", unique("cam")));
            Map<String, Object> second = with(camera(), "firmwareId", first.get("firmwareId"));

            CyclicBarrier start = new CyclicBarrier(2);
            Answer deleted;
            Answer added;
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<Answer> deletion = pool.submit(() -> {
                    start.await();
                    return call("DELETE", "/api/v1/devices/" + old, superAdmin, null);
                });
                Future<Answer> addition = pool.submit(() -> {
                    start.await();
                    return call("POST", CAMERAS, adminA, second);
                });
                deleted = deletion.get();
                added = addition.get();
            }

            assertThat(deleted.status()).as("round %d: %s", round, deleted.body()).isEqualTo(204);
            assertThat(added.status()).as("round %d: %s", round, added.body()).isEqualTo(201);
            assertThat(activeHardwareId(platformId(added))).as("round %d", round).isEqualTo(first.get("firmwareId"));
            assertThat(rows(old)).isZero();
        }
    }

    @Test
    void deletingADeviceAfterItsFormerIdWasTakenUpKeepsTheNewMapping() {
        Map<String, Object> first = camera();
        UUID old = platformId(call("POST", CAMERAS, adminA, first));
        call("PUT", streaming(old), adminA, with(first, "firmwareId", unique("cam")));
        UUID added = platformId(call("POST", CAMERAS, adminA, with(camera(), "firmwareId", first.get("firmwareId"))));

        deviceService.deleteDevice(old, SUPER_ADMIN_CALLER);

        assertThat(activeHardwareId(added)).isEqualTo(first.get("firmwareId"));
        assertStatus(call("POST", CAMERAS, adminB, with(camera(), "firmwareId", first.get("firmwareId"))), 409);
    }
}
