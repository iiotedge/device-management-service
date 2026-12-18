package com.iotmining.services.dms.controller;

import com.iotmining.services.dms.model.Device;
import com.iotmining.services.dms.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Who can read and change a device and its hardware mapping: roles against tenants. */
class DeviceOwnershipTest extends PostgresIntegrationTest {

    private static final String DEVICES = "/api/v1/devices";
    /** Some changes need this role in addition to the ownership. */
    private static final String TENANT_ADMIN = "ROLE_TENANT_ADMIN";

    private final UUID owner = UUID.randomUUID();
    private final UUID sharedWith = UUID.randomUUID();
    private final UUID stranger = UUID.randomUUID();

    private UUID privateDevice;
    private UUID sharedDevice;
    private UUID publicDevice;

    @BeforeEach
    void devices() {
        privateDevice = device(false);
        sharedDevice = device(false);
        jdbc.update("insert into device_assigned_customers (device_id, assigned_customer_id) values (?, ?)",
                sharedDevice, sharedWith.toString());
        publicDevice = device(true);
    }

    private UUID device(boolean isPublic) {
        Device device = savedDevice(owner, "pump");
        UUID id = device.getDeviceId();
        jdbc.update("update devices set is_public = ? where device_id = ?", isPublic, id);
        assertThat(putIdentity(id, token(owner, "ROLE_ADMIN"), "HW-" + id).status()).isEqualTo(200);
        return id;
    }

    private Answer putIdentity(UUID deviceId, String token, String hardwareId) {
        return call("PUT", "/api/v1/devices/" + deviceId + "/identity", token,
                Map.of("hardwareId", hardwareId, "identityType", "SN"));
    }

    private Answer getIdentity(UUID deviceId, String token) {
        return call("GET", "/api/v1/devices/" + deviceId + "/identity", token, null);
    }

    private Answer rename(UUID deviceId, String token) {
        return call("PUT", "/api/v1/devices/" + deviceId, token, Map.of("deviceName", "renamed"));
    }

    private String activeHardwareId(UUID deviceId) {
        return jdbc.queryForObject("select hardware_id from device_identity where device_id = ? and is_active",
                String.class, deviceId);
    }

    private String nameOf(UUID deviceId) {
        return jdbc.queryForObject("select device_name from devices where device_id = ?", String.class, deviceId);
    }

    // ----- PUT identity ---------------------------------------------------

    @ParameterizedTest
    @CsvSource({"ROLE_ADMIN,200", "ROLE_MANAGER,200", "ROLE_USER,403"})
    void ownerNeedsAnAdminOrManagerRoleToChangeTheMapping(String role, int expected) {
        Answer answer = putIdentity(privateDevice, token(owner, role), "NEW-" + privateDevice);

        assertThat(answer.status()).as(answer.body()).isEqualTo(expected);
        assertThat(activeHardwareId(privateDevice))
                .isEqualTo((expected == 200 ? "NEW-" : "HW-") + privateDevice);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROLE_ADMIN", "ROLE_MANAGER", "ROLE_USER"})
    void nobodyElseCanChangeTheMapping(String role) {
        for (UUID device : new UUID[]{privateDevice, sharedDevice, publicDevice}) {
            for (UUID tenant : new UUID[]{sharedWith, stranger}) {
                assertThat(putIdentity(device, token(tenant, role), "NEW-" + device).status()).isEqualTo(404);
            }
            assertThat(activeHardwareId(device)).isEqualTo("HW-" + device);
        }
    }

    @Test
    void superAdminCanChangeAnyMapping() {
        assertThat(putIdentity(privateDevice, token(stranger, "ROLE_SUPER_ADMIN"), "NEW-" + privateDevice).status())
                .isEqualTo(200);
        assertThat(activeHardwareId(privateDevice)).isEqualTo("NEW-" + privateDevice);
    }

    // ----- GET identity ---------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"ROLE_ADMIN", "ROLE_MANAGER", "ROLE_USER"})
    void mappingIsReadableByWhoeverCanReadTheDevice(String role) {
        assertThat(getIdentity(privateDevice, token(owner, role)).status()).isEqualTo(200);
        assertThat(getIdentity(sharedDevice, token(sharedWith, role)).status()).isEqualTo(200);
        assertThat(getIdentity(publicDevice, token(stranger, role)).status()).isEqualTo(200);

        assertThat(getIdentity(privateDevice, token(stranger, role)).status()).isEqualTo(404);
        assertThat(getIdentity(sharedDevice, token(stranger, role)).status()).isEqualTo(404);
    }

    @Test
    void aForeignDeviceLooksLikeAMissingOne() {
        String token = token(stranger, "ROLE_ADMIN");

        assertThat(withoutTimestamp(getIdentity(privateDevice, token)))
                .isEqualTo(withoutTimestamp(getIdentity(UUID.randomUUID(), token)));
        assertThat(withoutTimestamp(putIdentity(privateDevice, token, "X1")))
                .isEqualTo(withoutTimestamp(putIdentity(UUID.randomUUID(), token, "X1")));
        assertThat(withoutTimestamp(rename(privateDevice, token)))
                .isEqualTo(withoutTimestamp(rename(UUID.randomUUID(), token)));
    }

    private static String withoutTimestamp(Answer answer) {
        return answer.status() + answer.body().replaceFirst("\"timestamp\":\"[^\"]*\",?", "");
    }

    /** The calls of the dashboard's hardware mapping panel, in its order. */
    @Test
    void mappingPanelWorksForTheOwner() {
        String token = token(owner, "ROLE_ADMIN");
        UUID device = savedDevice(owner, "new device").getDeviceId();
        String first = "AA:BB:" + device;
        String second = "CC:DD:" + device;

        assertThat(getIdentity(device, token).status()).as("nothing mapped yet").isEqualTo(404);
        assertThat(tree(putIdentity(device, token, first)).get("hardwareId").asText()).isEqualTo(first);
        assertThat(tree(getIdentity(device, token)).get("hardwareId").asText()).isEqualTo(first);
        assertThat(tree(putIdentity(device, token, second)).get("hardwareId").asText()).isEqualTo(second);
        assertThat(tree(getIdentity(device, token)).get("hardwareId").asText()).isEqualTo(second);
    }

    // ----- PUT device -----------------------------------------------------

    @ParameterizedTest
    @CsvSource({"ROLE_ADMIN,200", "ROLE_MANAGER,200", "ROLE_USER,403"})
    void ownerNeedsAnAdminOrManagerRoleToUpdateTheDevice(String role, int expected) {
        Answer answer = rename(privateDevice, token(owner, role));

        assertThat(answer.status()).as(answer.body()).isEqualTo(expected);
        assertThat(nameOf(privateDevice)).isEqualTo(expected == 200 ? "renamed" : "pump");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROLE_ADMIN", "ROLE_MANAGER", "ROLE_USER"})
    void sharedAndPublicDevicesAreReadOnlyForOthers(String role) {
        assertThat(call("GET", "/api/v1/devices/" + sharedDevice, token(sharedWith, role), null).status()).isEqualTo(200);
        assertThat(call("GET", "/api/v1/devices/" + publicDevice, token(stranger, role), null).status()).isEqualTo(200);

        for (UUID device : new UUID[]{privateDevice, sharedDevice, publicDevice}) {
            for (UUID tenant : new UUID[]{sharedWith, stranger}) {
                assertThat(rename(device, token(tenant, role)).status()).isEqualTo(404);
            }
            assertThat(nameOf(device)).isEqualTo("pump");
        }
    }

    @Test
    void superAdminCanUpdateAnyDevice() {
        assertThat(rename(privateDevice, token(stranger, "ROLE_SUPER_ADMIN")).status()).isEqualTo(200);
    }

    // ----- PUT state ------------------------------------------------------

    private Answer switchOn(UUID deviceId, String token) {
        return call("PUT", DEVICES + "/" + deviceId + "/state?state=ON", token, null);
    }

    private String stateOf(UUID deviceId) {
        return jdbc.queryForObject("select state from devices where device_id = ?", String.class, deviceId);
    }

    @ParameterizedTest
    @CsvSource({"ROLE_ADMIN,200", "ROLE_MANAGER,200", "ROLE_USER,403"})
    void theStateIsChangedByTheOwnersAdminOrManagerOnly(String role, int expected) {
        for (UUID device : new UUID[]{sharedDevice, publicDevice, privateDevice}) {
            for (UUID tenant : new UUID[]{sharedWith, stranger}) {
                assertThat(switchOn(device, token(tenant, role)).status()).isEqualTo(404);
            }
            assertThat(stateOf(device)).isEqualTo("IDLE");

            assertThat(switchOn(device, token(owner, role)).status()).isEqualTo(expected);
            assertThat(stateOf(device)).isEqualTo(expected == 200 ? "ON" : "IDLE");
        }
    }

    @Test
    void superAdminCanChangeAnyState() {
        assertThat(switchOn(privateDevice, token(stranger, "ROLE_SUPER_ADMIN")).status()).isEqualTo(200);
        assertThat(switchOn(UUID.randomUUID(), token(stranger, "ROLE_SUPER_ADMIN")).status()).isEqualTo(404);
    }

    // ----- DELETE device, new credentials -----------------------------------

    private Answer delete(UUID deviceId, String token) {
        return call("DELETE", DEVICES + "/" + deviceId, token, null);
    }

    private Answer rotate(UUID deviceId, String token) {
        return call("POST", DEVICES + "/" + deviceId + "/credentials/rotate", token, null);
    }

    private String accessTokenOf(UUID deviceId) {
        return jdbc.queryForObject("select access_token from devices where device_id = ?", String.class, deviceId);
    }

    private boolean exists(UUID deviceId) {
        return deviceService.getDeviceById(deviceId) != null;
    }

    @Test
    void anAdminOfAnotherTenantCanNeitherDeleteNorRotate() {
        for (UUID device : new UUID[]{sharedDevice, publicDevice, privateDevice}) {
            String accessToken = accessTokenOf(device);
            for (UUID tenant : new UUID[]{sharedWith, stranger}) {
                assertThat(delete(device, token(tenant, TENANT_ADMIN)).status()).isEqualTo(404);
                assertThat(rotate(device, token(tenant, TENANT_ADMIN)).status()).isEqualTo(404);
            }
            assertThat(accessTokenOf(device)).isEqualTo(accessToken);
        }
    }

    @Test
    void theOwnersAdminAndASuperAdminCanDeleteAndRotate() {
        for (String token : new String[]{token(owner, TENANT_ADMIN), token(stranger, "ROLE_SUPER_ADMIN")}) {
            UUID device = device(false);
            String accessToken = accessTokenOf(device);

            assertThat(tree(rotate(device, token)).get("accessToken").asText())
                    .isEqualTo(accessTokenOf(device)).isNotEqualTo(accessToken);
            assertThat(delete(device, token).status()).isEqualTo(204);
            assertThat(exists(device)).isFalse();
        }
    }

    // ----- several devices at once ------------------------------------------

    private Answer bulk(String operation, String token, UUID... deviceIds) {
        return call("POST", DEVICES + "/" + operation, token, List.of(deviceIds));
    }

    /** One result per device, in the order of the request. */
    private List<String> results(Answer answer) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        return tree(answer).get("results").findValuesAsText("status");
    }

    @Test
    void bulkChangesSkipDevicesOfOtherTenantsLikeMissingOnes() {
        UUID own = savedDevice(stranger, "own").getDeviceId();
        String token = token(stranger, TENANT_ADMIN);
        UUID[] devices = {privateDevice, sharedDevice, publicDevice, UUID.randomUUID(), own};

        Answer states = bulk("bulk-state?state=ON", token, devices);
        assertThat(results(states)).containsExactly("SKIPPED", "SKIPPED", "SKIPPED", "SKIPPED", "UPDATED");
        assertThat(tree(states).get("results").findValuesAsText("error")).filteredOn(e -> !"null".equals(e))
                .containsOnly("Device not found").hasSize(4);
        assertThat(states.body()).doesNotContain("pump");

        Answer deletions = bulk("bulk-delete", token, devices);
        assertThat(results(deletions)).containsExactly("SKIPPED", "SKIPPED", "SKIPPED", "SKIPPED", "DELETED");

        for (UUID device : new UUID[]{sharedDevice, publicDevice, privateDevice}) {
            assertThat(stateOf(device)).isEqualTo("IDLE");
        }
        assertThat(exists(own)).isFalse();
    }

    @Test
    void superAdminCanBulkChangeAnyDevice() {
        String token = token(stranger, "ROLE_SUPER_ADMIN");

        assertThat(results(bulk("bulk-state?state=ON", token, privateDevice, sharedDevice)))
                .containsExactly("UPDATED", "UPDATED");
        assertThat(results(bulk("bulk-delete", token, privateDevice, sharedDevice)))
                .containsExactly("DELETED", "DELETED");
    }

    // ----- POST device with an id --------------------------------------------

    private Answer create(UUID deviceId, UUID tenant, String token) {
        return call("POST", DEVICES, token,
                Map.of("deviceId", deviceId, "tenantId", tenant, "deviceName", "created"));
    }

    private UUID tenantOf(UUID deviceId) {
        return jdbc.queryForObject("select tenant_id from devices where device_id = ?", UUID.class, deviceId);
    }

    @Test
    void creatingWithTheIdOfAnotherTenantsDeviceIsRefused() {
        for (UUID device : new UUID[]{sharedDevice, publicDevice, privateDevice}) {
            assertThat(create(device, stranger, token(stranger, TENANT_ADMIN)).status()).isEqualTo(404);
            assertThat(tenantOf(device)).isEqualTo(owner);
            assertThat(nameOf(device)).isEqualTo("pump");
        }
    }

    @Test
    void creatingWithAFreeOrOwnIdWorksAsBefore() {
        UUID device = UUID.randomUUID();
        String token = token(stranger, TENANT_ADMIN);

        assertThat(create(device, stranger, token).status()).isEqualTo(201);
        assertThat(create(device, stranger, token).status()).isEqualTo(201);
        assertThat(tenantOf(device)).isEqualTo(stranger);
        assertThat(call("POST", DEVICES, token, Map.of("tenantId", stranger, "deviceName", "no id")).status())
                .isEqualTo(201);
        assertThat(create(UUID.randomUUID(), owner, token).status()).as("for another tenant").isEqualTo(403);
    }

    // ----- sharing and assignment ---------------------------------------------

    @Test
    void sharingAndAssigningAreForTheOwnersAdmin() {
        String customer = "/assign-owner/" + UUID.randomUUID();
        for (UUID device : new UUID[]{sharedDevice, publicDevice, privateDevice}) {
            String path = DEVICES + "/" + device;
            for (UUID tenant : new UUID[]{sharedWith, stranger}) {
                String token = token(tenant, TENANT_ADMIN);
                assertThat(call("POST", path + "/share/" + stranger, token, null).status()).isEqualTo(403);
                assertThat(call("DELETE", path + "/share/" + sharedWith, token, null).status()).isEqualTo(403);
                assertThat(call("POST", path + customer, token, null).status()).isEqualTo(403);
            }
        }
        assertThat(call("POST", DEVICES + "/" + privateDevice + "/share/" + stranger,
                token(owner, TENANT_ADMIN), null).status()).isEqualTo(200);
        assertThat(getIdentity(privateDevice, token(stranger, "ROLE_USER")).status()).isEqualTo(200);
    }

    // ----- other callers --------------------------------------------------

    @Test
    void serviceKeyReadsButDoesNotChange() {
        Map<String, String> serviceKey = Map.of("X-Internal-API-Key", INTERNAL_API_KEY);
        String path = "/api/v1/devices/" + privateDevice;

        assertThat(call("GET", path, serviceKey, null).status()).isEqualTo(200);
        assertThat(call("GET", path + "/identity", serviceKey, null).status()).isEqualTo(200);
        assertThat(call("PUT", path, serviceKey, Map.of("deviceName", "renamed")).status()).isEqualTo(404);
        assertThat(call("PUT", path + "/identity", serviceKey,
                Map.of("hardwareId", "X2", "identityType", "SN")).status()).isEqualTo(404);
        assertThat(call("PUT", path + "/state?state=ON", serviceKey, null).status()).isEqualTo(404);
    }

    @Test
    void withoutATokenNothingIsReachable() {
        assertThat(getIdentity(privateDevice, null).status()).isEqualTo(403);
        assertThat(putIdentity(privateDevice, null, "X3").status()).isEqualTo(403);
        assertThat(rename(privateDevice, null).status()).isEqualTo(403);
        assertThat(switchOn(privateDevice, null).status()).isEqualTo(403);
    }
}
