package com.iotmining.services.dms.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotmining.services.dms.support.CameraIntegrationTest;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** A camera and its records always belong to the tenant of its device, also after the device moves. */
class CameraTenantTest extends CameraIntegrationTest {

    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();
    private final String adminA = token(a, "ROLE_ADMIN");
    private final String adminB = token(b, "ROLE_ADMIN");
    private final String superAdmin = token(UUID.randomUUID(), "ROLE_SUPER_ADMIN");

    private Answer move(UUID deviceId, UUID tenant) {
        return call("POST", "/api/v1/devices", superAdmin, Map.of("deviceId", deviceId, "tenantId", tenant,
                "deviceName", "now-B", "category", "CAMERA", "deviceType", "GENERIC_CAMERA", "protocol", "MQTT"));
    }

    private UUID tenantIn(String table, UUID deviceId) {
        String active = table.equals("device_identity") ? " and is_active" : "";
        return jdbc.queryForObject("select tenant_id from " + table + " where device_id = ?" + active,
                UUID.class, deviceId);
    }

    private JsonNode record(UUID deviceId) {
        return tree(internal("/internal/v1/cameras/" + deviceId + "/streaming"));
    }

    private JsonNode resolved(Map<String, Object> camera) {
        return tree(internal("/internal/v1/cameras/resolve?groupId=" + camera.get("groupId")
                + "&nodeId=" + camera.get("nodeId") + "&firmwareId=" + camera.get("firmwareId")));
    }

    private String nameOf(UUID deviceId) {
        return jdbc.queryForObject("select device_name from devices where device_id = ?", String.class, deviceId);
    }

    private void assertClaimed(Answer answer) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(409);
        assertThat(tree(answer).get("code").asText()).isEqualTo("ALREADY_CLAIMED");
    }

    @Test
    void aDeviceWithStreamingDoesNotMove() {
        UUID device = platformId(call("POST", CAMERAS, adminA, camera()));

        Answer move = move(device, b);

        assertThat(move.status()).as(move.body()).isEqualTo(409);
        assertThat(tree(move).get("message").asText()).contains("End streaming");
        assertThat(move.body()).doesNotContain("Exception", "at com.");
        for (String table : new String[]{"devices", "device_identity", "camera_streaming"}) {
            assertThat(tenantIn(table, device)).as(table).isEqualTo(a);
        }
        assertThat(nameOf(device)).isNotEqualTo("now-B");
    }

    @Test
    void aDeviceWithoutStreamingMovesWithAllItsMappings() {
        UUID device = savedDevice(a, "pump").getDeviceId();
        for (String hardwareId : new String[]{unique("HW"), unique("HW"), unique("HW")}) {
            assertThat(call("PUT", "/api/v1/devices/" + device + "/identity", adminA,
                    Map.of("hardwareId", hardwareId, "identityType", "SN")).status()).isEqualTo(200);
        }

        assertThat(move(device, b).status()).isEqualTo(201);

        assertThat(tenantIn("devices", device)).isEqualTo(b);
        assertThat(count("select count(*) from device_identity where device_id = ?", device)).isEqualTo(3);
        assertThat(count("select count(*) from device_identity where device_id = ? and tenant_id = ?", device, b))
                .as("active and former mappings").isEqualTo(3);
        assertThat(call("GET", "/api/v1/devices/" + device + "/identity", adminB, null).status()).isEqualTo(200);
        assertThat(call("GET", "/api/v1/devices/" + device + "/identity", adminA, null).status()).isEqualTo(404);
    }

    /** A onboards, a super admin moves the device to B, and A repeats the onboarding. */
    @Test
    void theOldTenantCannotTakeBackAMovedCamera() {
        Map<String, Object> camera = camera();
        UUID device = platformId(call("POST", CAMERAS, adminA, camera));
        assertThat(move(device, b).status()).as("not while it streams").isEqualTo(409);
        assertThat(call("DELETE", streaming(device), superAdmin, null).status()).isEqualTo(204);

        assertThat(move(device, b).status()).isEqualTo(201);
        assertThat(tenantIn("device_identity", device)).isEqualTo(b);

        Map<String, Object> repeated = with(with(with(camera, "commandToken", "a-second-token"),
                "name", "renamed-by-A"), "nodeId", "redirected");
        assertClaimed(call("POST", CAMERAS, adminA, repeated));
        assertThat(nameOf(device)).isEqualTo("now-B");
        assertThat(count("select count(*) from camera_streaming where device_id = ?", device)).isZero();

        assertThat(call("PUT", streaming(device), adminB, with(camera, "commandToken", "b-token-1")).status())
                .isEqualTo(200);
        assertThat(record(device).get("tenantId").asText()).isEqualTo(b.toString());
        assertThat(resolved(camera).get("tenantId").asText()).isEqualTo(b.toString());

        assertClaimed(call("POST", CAMERAS, adminA, repeated));
        assertThat(nameOf(device)).isEqualTo("now-B");
        assertThat(tree(call("GET", streaming(device), adminB, null)).get("nodeId").asText()).isEqualTo("gate-1");
        assertThat(storedToken(device)).isEqualTo("b-token-1");
        assertThat(call("GET", streaming(device), adminA, null).status()).isEqualTo(404);
    }

    /** Rows written before the tenant was kept in step: the device's own tenant still decides. */
    @Test
    void aMappingWithAnOutdatedTenantDoesNotDecide() {
        Map<String, Object> camera = camera();
        UUID device = platformId(call("POST", CAMERAS, adminA, camera));
        jdbc.update("update devices set tenant_id = ?, device_name = 'now-B' where device_id = ?", b, device);

        assertThat(record(device).get("tenantId").asText()).isEqualTo(b.toString());
        assertThat(resolved(camera).get("tenantId").asText()).isEqualTo(b.toString());

        assertClaimed(call("POST", CAMERAS, adminA, with(with(camera, "commandToken", "a-second-token"),
                "nodeId", "redirected")));
        assertThat(nameOf(device)).isEqualTo("now-B");
        assertThat(storedToken(device)).isEqualTo("first-token");
        assertThat(tree(call("GET", streaming(device), adminB, null)).get("nodeId").asText()).isEqualTo("gate-1");

        assertThat(call("PUT", streaming(device), adminB, camera).status()).isEqualTo(200);
        assertThat(tenantIn("camera_streaming", device)).isEqualTo(b);
        assertThat(tenantIn("device_identity", device)).isEqualTo(b);
        assertThat(call("POST", CAMERAS, adminB, camera).status()).isEqualTo(200);
    }

    @Test
    void aSuperAdminsChangeKeepsTheTenantOfTheDevice() {
        Map<String, Object> camera = camera();
        UUID device = platformId(call("POST", CAMERAS, adminA, camera));

        assertThat(call("PUT", streaming(device), superAdmin, with(camera, "nodeId", "gate-2")).status())
                .isEqualTo(200);

        for (String table : new String[]{"devices", "device_identity", "camera_streaming"}) {
            assertThat(tenantIn(table, device)).as(table).isEqualTo(a);
        }
        assertThat(record(device).get("tenantId").asText()).isEqualTo(a.toString());
    }
}
