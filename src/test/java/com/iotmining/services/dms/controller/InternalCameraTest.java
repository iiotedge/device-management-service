package com.iotmining.services.dms.controller;

import com.iotmining.services.dms.support.CameraIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.skyscreamer.jsonassert.JSONAssert;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The reads for other services: who gets in, and what they get. */
class InternalCameraTest extends CameraIntegrationTest {

    private final UUID tenant = UUID.randomUUID();
    private final String admin = token(tenant, "ROLE_ADMIN");

    private UUID onboarded(Map<String, Object> camera) {
        Answer answer = call("POST", CAMERAS, admin, camera);
        assertThat(answer.status()).as(answer.body()).isEqualTo(201);
        return platformId(answer);
    }

    private static String record(Object id) {
        return "/internal/v1/cameras/" + id + "/streaming";
    }

    private static String resolve(Object groupId, Object nodeId, Object firmwareId) {
        return "/internal/v1/cameras/resolve?groupId=" + groupId + "&nodeId=" + nodeId + "&firmwareId=" + firmwareId;
    }

    private static String resolve(Map<String, Object> camera) {
        return resolve(camera.get("groupId"), camera.get("nodeId"), camera.get("firmwareId"));
    }

    // ----- who gets in -----------------------------------------------------

    @Test
    void onlyTheServiceTokenOpensTheInternalPaths() {
        Map<String, Object> camera = camera();
        UUID id = onboarded(camera);

        for (String path : new String[]{record(id), resolve(camera), record(UUID.randomUUID()), "/internal/other"}) {
            for (Map<String, String> headers : java.util.List.<Map<String, String>>of(
                    Map.of(),
                    Map.of("X-Service-Token", "wrong"),
                    Map.of("X-Service-Token", ""),
                    Map.of("X-Service-Token", SERVICE_TOKEN + "x"),
                    Map.of("X-Service-Token", SERVICE_TOKEN.substring(1)),
                    Map.of("X-Internal-API-Key", INTERNAL_API_KEY),
                    Map.of("X-Internal-API-Key", SERVICE_TOKEN),
                    Map.of("Authorization", "Bearer " + SERVICE_TOKEN),
                    Map.of("Authorization", "Bearer " + admin),
                    Map.of("Authorization", "Bearer " + token(tenant, "ROLE_SUPER_ADMIN")),
                    Map.of("Authorization", "Bearer " + token(tenant, "ROLE_CAMERA_SERVICE")))) {
                Answer answer = call("GET", path, headers, null);

                assertThat(answer.status()).as("%s with %s", path, headers.keySet()).isEqualTo(401);
                assertThat(answer.contentType()).startsWith("application/problem+json");
                assertThat(tree(answer).get("code").asText()).isEqualTo("UNAUTHENTICATED");
                assertThat(answer.body()).doesNotContain(id + "\",", "v1:");
            }
        }
        assertThat(internal(record(id)).status()).isEqualTo(200);
        assertThat(internal(resolve(camera)).status()).isEqualTo(200);
    }

    @Test
    void theServiceTokenOpensNothingElse() {
        UUID id = onboarded(camera());

        assertThat(internal("/api/v1/devices/" + id).status()).isEqualTo(403);
        assertThat(internal(streaming(id)).status()).isEqualTo(401);
    }

    // ----- the streaming record ----------------------------------------------

    @Test
    void theRecordHoldsTheEncryptedTokenAndTheTimeOfTheLastChange() {
        Map<String, Object> camera = camera();
        long before = System.currentTimeMillis();
        UUID id = onboarded(camera);

        var created = tree(internal(record(id)));

        assertThat(created.get("deviceId").asText()).isEqualTo(id.toString());
        assertThat(created.get("tenantId").asText()).isEqualTo(tenant.toString());
        assertThat(created.get("firmwareId").asText()).isEqualTo(camera.get("firmwareId"));
        assertThat(created.get("commandTokenEnc").asText()).startsWith("v1:");
        assertThat(created.get("updatedAt").isIntegralNumber()).isTrue();
        assertThat(created.get("updatedAt").asLong()).isBetween(before, System.currentTimeMillis());
        assertThat(created.has("subStream")).isFalse();
        assertThat(created.has("lanWhep")).isFalse();

        String changed = unique("cam");
        call("PUT", streaming(id), admin, with(with(camera, "firmwareId", changed), "commandToken", null));
        var updated = tree(internal(record(id)));
        assertThat(updated.get("firmwareId").asText()).isEqualTo(changed);
        assertThat(updated.get("commandTokenEnc")).isEqualTo(created.get("commandTokenEnc"));
        assertThat(updated.get("updatedAt").asLong()).isGreaterThan(created.get("updatedAt").asLong());
    }

    @Test
    void everythingWithoutARecordIsNotFound() {
        UUID noCamera = savedDevice(tenant, "pump").getDeviceId();
        UUID ended = onboarded(camera());
        call("DELETE", streaming(ended), admin, null);

        for (Object id : new Object[]{UUID.randomUUID(), noCamera, ended, "cam-legacy-1"}) {
            Answer answer = internal(record(id));
            assertThat(answer.status()).as("%s", id).isEqualTo(404);
            assertThat(tree(answer).get("code").asText()).isEqualTo("NOT_FOUND");
        }
    }

    // ----- from the camera's own ids to the device -----------------------------

    @Test
    void allThreeIdsMustBelongToTheSameDevice() {
        Map<String, Object> one = camera();
        Map<String, Object> two = camera();
        UUID id = onboarded(one);
        onboarded(two);

        assertThat(tree(internal(resolve(one))).get("deviceId").asText()).isEqualTo(id.toString());
        for (String field : new String[]{"firmwareId", "groupId"}) {
            assertThat(internal(resolve(with(one, field, two.get(field)))).status()).as(field).isEqualTo(404);
            assertThat(internal(resolve(with(one, field, "unknown"))).status()).as(field).isEqualTo(404);
        }
        assertThat(internal(resolve(with(one, "nodeId", "gate-2"))).status()).isEqualTo(404);
    }

    @Test
    void aChangedHardwareMappingNoLongerResolves() {
        Map<String, Object> camera = camera();
        UUID id = onboarded(camera);
        String other = unique("HW");

        assertThat(call("PUT", "/api/v1/devices/" + id + "/identity", admin,
                Map.of("hardwareId", other, "identityType", "SN")).status()).isEqualTo(200);

        assertThat(internal(resolve(camera)).status()).isEqualTo(404);
        assertThat(internal(resolve(with(camera, "firmwareId", other))).status()).isEqualTo(200);
    }

    @Test
    void aPublicDeviceAddsNobodyToTheAllowedIds() {
        Map<String, Object> camera = camera();
        UUID id = onboarded(camera);
        jdbc.update("update devices set is_public = true where device_id = ?", id);

        assertThat(tree(internal(resolve(camera))).get("allowedIds")).hasSize(1);
        assertThat(tree(internal(resolve(camera))).at("/allowedIds/0").asText()).isEqualTo(tenant.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"groupId", "nodeId", "firmwareId"})
    void aMissingParameterIsABadRequest(String missing) {
        Answer answer = internal(resolve(camera()).replace(missing + "=", "other="));

        assertThat(answer.status()).isEqualTo(400);
        assertThat(tree(answer).get("code").asText()).isEqualTo("MALFORMED_REQUEST");
        assertThat(tree(answer).at("/errors/0/pointer").asText()).isEqualTo(missing);
    }

    // ----- recorded for the services that read it -------------------------------

    /** The two files in contracts/ are what other services test against. The token in them is an example. */
    @Test
    void theAnswersAreTheRecordedOnes() throws Exception {
        UUID device = UUID.fromString("3f2504e0-4f89-41d3-9a0c-0305e82c3301");
        UUID owner = UUID.fromString("7c9e6679-7425-40de-944b-e07fc1f90ae7");
        UUID customer = UUID.fromString("16fd2706-8baf-433b-82eb-8c7fada847da");
        Timestamp changed = new Timestamp(1797511737000L);
        jdbc.update("insert into customers (id, tenant_id, name) values (?, ?, 'Customer')", customer, owner);
        jdbc.update("insert into devices (device_id, tenant_id, device_name, is_public, customer_id) "
                + "values (?, ?, 'Gate', true, ?)", device, owner, customer);
        for (String assigned : new String[]{"886313e1-3b8a-5372-9b90-0c9aee199e5d", owner.toString(), "user-9"}) {
            jdbc.update("insert into device_assigned_customers (device_id, assigned_customer_id) values (?, ?)",
                    device, assigned);
        }
        jdbc.update("insert into device_identity (id, device_id, tenant_id, hardware_id, identity_type, is_active, "
                + "created_at) values (?, ?, ?, 'cam-0042', 'SN', true, ?)", UUID.randomUUID(), device, owner, changed);
        jdbc.update("insert into camera_streaming (device_id, tenant_id, group_id, node_id, command_token_enc, "
                        + "sub_stream, lan_whep, created_at, updated_at) values (?, ?, 'site-1', 'gate-1', ?, true, ?, ?, ?)",
                device, owner, "v1:oKGio6Slpqeoqaqrg2AdQDWnZ5IBBOq2dRvtqh_HPH6_h3OU882VLL2h-AkfAAHJ3n3M",
                "{\"host\":\"camera-1.local\",\"port\":8889,\"paths\":{\"main\":\"live\",\"sub\":\"sub\"}}",
                changed, changed);

        JSONAssert.assertEquals(recorded("internal-camera-streaming.json"), internal(record(device)).body(), true);
        JSONAssert.assertEquals(recorded("internal-camera-resolve.json"),
                internal(resolve("site-1", "gate-1", "cam-0042")).body(), true);
        assertThat(storedToken(device, EXAMPLE_KEY)).isEqualTo("example-camera-token-01");
    }

    private static String recorded(String name) throws Exception {
        return new ClassPathResource("contracts/" + name).getContentAsString(StandardCharsets.UTF_8);
    }
}
