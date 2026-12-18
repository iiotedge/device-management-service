package com.iotmining.services.dms.controller;

import com.iotmining.services.dms.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Without its two secrets the service runs, and only the camera endpoints are unavailable. */
class CameraStreamingOffTest extends PostgresIntegrationTest {

    private final UUID tenant = UUID.randomUUID();
    private final String admin = token(tenant, "ROLE_ADMIN");

    private void assertNotConfigured(Answer answer) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(503);
        assertThat(answer.contentType()).startsWith("application/problem+json");
        assertThat(tree(answer).get("code").asText()).isEqualTo("STREAMING_NOT_CONFIGURED");
    }

    @Test
    void allCameraEndpointsAnswer503() {
        String streaming = "/api/v1/devices/" + savedDevice(tenant, "camera").getDeviceId() + "/streaming";
        Map<String, String> anyToken = Map.of("X-Service-Token", "");

        assertNotConfigured(call("POST", "/api/v1/devices/cameras", admin, Map.of()));
        assertNotConfigured(call("GET", streaming, admin, null));
        assertNotConfigured(call("PUT", streaming, admin, Map.of()));
        assertNotConfigured(call("DELETE", streaming, admin, null));
        assertNotConfigured(call("GET", "/internal/v1/cameras/" + UUID.randomUUID() + "/streaming", anyToken, null));
        assertNotConfigured(call("GET", "/internal/v1/cameras/resolve?groupId=a&nodeId=b&firmwareId=c", anyToken, null));
    }

    @Test
    void theRoleIsStillCheckedFirst() {
        assertThat(call("POST", "/api/v1/devices/cameras", (String) null, Map.of()).status()).isEqualTo(401);
        assertThat(call("POST", "/api/v1/devices/cameras", token(tenant, "ROLE_USER"), Map.of()).status()).isEqualTo(403);
    }

    @Test
    void devicesWorkAsUsualIncludingDeletion() {
        UUID device = savedDevice(tenant, "pump").getDeviceId();
        String path = "/api/v1/devices/" + device;

        assertThat(call("GET", path, admin, null).status()).isEqualTo(200);
        assertThat(call("DELETE", path, token(tenant, "ROLE_SUPER_ADMIN"), null).status()).isEqualTo(204);
        assertThat(deviceService.getDeviceById(device)).isNull();
    }
}
