package com.iotmining.services.dms.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.iotmining.services.dms.security.DeviceSecurityEvaluator;
import com.iotmining.services.dms.services.DeviceService;
import com.iotmining.services.dms.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * A device that moves to another tenant after the request of a user of its old
 * tenant was checked, but before the change is written: the change is not made,
 * and the answer is the one for another tenant's device.
 */
class ChangeDuringMoveTest extends PostgresIntegrationTest {

    @MockitoSpyBean
    private DeviceSecurityEvaluator deviceSecurity;
    @MockitoSpyBean
    private DeviceService devices;

    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();
    private final String adminA = token(a, "ROLE_ADMIN");
    /** Deleting, new credentials and saving with an id need this role. */
    private final String tenantAdminA = token(a, "ROLE_TENANT_ADMIN");
    private final String superAdmin = token(UUID.randomUUID(), "ROLE_SUPER_ADMIN");
    /** The access token that the move gives the device. */
    private final String tokenOfTheMove = "moved-" + UUID.randomUUID();

    /**
     * Runs once, right after the next owner check of a request. A bulk deletion
     * checks the owner itself, and a super admin is not checked: for them it runs
     * right before the deletion or the new token.
     */
    private final AtomicReference<Runnable> afterTheCheck = new AtomicReference<>();
    private final AtomicInteger moveStatus = new AtomicInteger();

    @BeforeEach
    void runAfterTheOwnerCheck() {
        doAnswer(this::checkThenStep).when(deviceSecurity).requireOwner(any(), any());
        doAnswer(this::stepThenChange).when(devices).deleteDevice(any(), any());
        doAnswer(this::stepThenChange).when(devices).rotateToken(any(), any());
        doAnswer(this::stepThenChange).when(devices).addSharedCustomer(any(), any(), any());
    }

    private Object checkThenStep(InvocationOnMock invocation) throws Throwable {
        Object allowed = invocation.callRealMethod();
        runTheStep();
        return allowed;
    }

    private Object stepThenChange(InvocationOnMock invocation) throws Throwable {
        runTheStep();
        return invocation.callRealMethod();
    }

    private void runTheStep() {
        Runnable step = afterTheCheck.getAndSet(null);
        if (step != null) {
            step.run();
        }
    }

    private void moveAfterTheCheck(UUID deviceId, UUID tenant) {
        afterTheCheck.set(() -> move(deviceId, tenant));
    }

    /** The request has a copy of the device from before the move, as if it had read it then. */
    private void copyThenMoveBeforeTheChange(UUID deviceId) {
        afterTheCheck.set(() -> {
            assertThat(deviceService.getDeviceById(deviceId).getTenantId()).isEqualTo(a);
            move(deviceId, b);
        });
    }

    private void move(UUID deviceId, UUID tenant) {
        moveStatus.set(call("POST", "/api/v1/devices", superAdmin, Map.of("deviceId", deviceId, "tenantId", tenant,
                "deviceName", "moved", "accessToken", tokenOfTheMove)).status());
    }

    private String column(String column, UUID deviceId) {
        return jdbc.queryForObject("select " + column + "::text from devices where device_id = ?",
                String.class, deviceId);
    }

    private String tenantOfMapping(String hardwareId) {
        return jdbc.queryForObject("select tenant_id::text from device_identity where hardware_id = ?",
                String.class, hardwareId);
    }

    private boolean exists(UUID deviceId) {
        return jdbc.queryForObject("select count(*) from devices where device_id = ?", Integer.class, deviceId) > 0;
    }

    /** A device of tenant A with a hardware mapping. */
    private UUID mappedDevice(String hardwareId) {
        UUID device = savedDevice(a, "pump").getDeviceId();
        assertThat(putIdentity(device, adminA, hardwareId).status()).isEqualTo(200);
        return device;
    }

    /** The device moved to tenant B as it was, with its mapping. */
    private void assertMovedAndUnchanged(UUID device, String hardwareId) {
        assertThat(moveStatus).hasValue(201);
        assertThat(column("tenant_id", device)).isEqualTo(b.toString());
        assertThat(column("device_name", device)).isEqualTo("moved");
        assertThat(column("access_token", device)).isEqualTo(tokenOfTheMove);
        assertThat(tenantOfMapping(hardwareId)).isEqualTo(b.toString());
    }

    private Answer delete(UUID deviceId, String token) {
        return call("DELETE", "/api/v1/devices/" + deviceId, token, null);
    }

    private Answer bulkDelete(String token, UUID... deviceIds) {
        return call("POST", "/api/v1/devices/bulk-delete", token, List.of(deviceIds));
    }

    private Answer rotate(UUID deviceId, String token) {
        return call("POST", "/api/v1/devices/" + deviceId + "/credentials/rotate", token, null);
    }

    private Answer replace(UUID deviceId, String token) {
        return call("POST", "/api/v1/devices", token, Map.of("deviceId", deviceId, "tenantId", a,
                "deviceName", "replaced"));
    }

    private Answer putIdentity(UUID deviceId, String token, String hardwareId) {
        return call("PUT", "/api/v1/devices/" + deviceId + "/identity", token,
                Map.of("hardwareId", hardwareId, "identityType", "SN"));
    }

    /** 404, with the body that a device of another tenant gets. */
    private void assertLooksLikeAnotherTenantsDevice(Answer answer, Answer anotherTenants) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(404);
        assertThat(anotherTenants.status()).isEqualTo(404);
        ObjectNode body = (ObjectNode) tree(answer);
        ObjectNode expected = (ObjectNode) tree(anotherTenants);
        body.remove("timestamp");
        expected.remove("timestamp");
        assertThat(body).isEqualTo(expected);
    }

    @Test
    void anUpdateCheckedBeforeTheMoveIsNotMade() {
        UUID device = savedDevice(a, "pump").getDeviceId();
        moveAfterTheCheck(device, b);

        Answer update = call("PUT", "/api/v1/devices/" + device, adminA, Map.of("deviceName", "renamed"));

        assertThat(moveStatus).hasValue(201);
        assertLooksLikeAnotherTenantsDevice(update,
                call("PUT", "/api/v1/devices/" + device, adminA, Map.of("deviceName", "renamed")));
        assertThat(column("device_name", device)).isEqualTo("moved");
        assertThat(column("tenant_id", device)).isEqualTo(b.toString());
    }

    @Test
    void aStateChangeCheckedBeforeTheMoveIsNotMade() {
        UUID device = savedDevice(a, "pump").getDeviceId();
        String state = column("state", device);
        moveAfterTheCheck(device, b);

        Answer change = call("PUT", "/api/v1/devices/" + device + "/state?state=ON", adminA, null);

        assertThat(moveStatus).hasValue(201);
        assertLooksLikeAnotherTenantsDevice(change,
                call("PUT", "/api/v1/devices/" + device + "/state?state=ON", adminA, null));
        assertThat(state).isNotEqualTo("ON");
        assertThat(column("state", device)).isEqualTo(state);
    }

    @Test
    void anIdentityChangeCheckedBeforeTheMoveIsNotMade() {
        UUID device = savedDevice(a, "pump").getDeviceId();
        String first = "HW-" + UUID.randomUUID();
        String second = "HW-" + UUID.randomUUID();
        assertThat(putIdentity(device, adminA, first).status()).isEqualTo(200);
        moveAfterTheCheck(device, b);

        Answer change = putIdentity(device, adminA, second);

        assertThat(moveStatus).hasValue(201);
        assertLooksLikeAnotherTenantsDevice(change, putIdentity(device, adminA, second));
        assertThat(jdbc.queryForList("select hardware_id from device_identity where device_id = ? and is_active",
                String.class, device)).containsExactly(first);
        assertThat(jdbc.queryForObject("select count(*) from device_identity where hardware_id = ?",
                Integer.class, second)).isZero();
        assertThat(jdbc.queryForObject("select tenant_id::text from device_identity where hardware_id = ?",
                String.class, first)).isEqualTo(b.toString());
    }

    /** A super admin may change any device; the change is made on the device as it is now. */
    @Test
    void aSuperAdminsUpdateDuringTheMoveKeepsTheNewTenant() {
        UUID device = savedDevice(a, "pump").getDeviceId();
        String hardwareId = "HW-" + UUID.randomUUID();
        assertThat(putIdentity(device, adminA, hardwareId).status()).isEqualTo(200);
        moveAfterTheCheck(device, b);

        Answer update = call("PUT", "/api/v1/devices/" + device, superAdmin, Map.of("deviceName", "renamed"));

        assertThat(moveStatus).hasValue(201);
        assertThat(update.status()).as(update.body()).isEqualTo(200);
        assertThat(column("device_name", device)).isEqualTo("renamed");
        assertThat(column("tenant_id", device)).isEqualTo(b.toString());
        assertThat(jdbc.queryForObject("select tenant_id::text from device_identity where hardware_id = ?",
                String.class, hardwareId)).isEqualTo(b.toString());
    }

    @Test
    void aDeletionCheckedBeforeTheMoveIsNotMade() {
        String hardwareId = "HW-" + UUID.randomUUID();
        UUID device = mappedDevice(hardwareId);
        moveAfterTheCheck(device, b);

        Answer deletion = delete(device, tenantAdminA);

        assertLooksLikeAnotherTenantsDevice(deletion, delete(device, tenantAdminA));
        assertMovedAndUnchanged(device, hardwareId);
    }

    @Test
    void aBulkDeletionCheckedBeforeTheMoveSkipsTheDevice() {
        String hardwareId = "HW-" + UUID.randomUUID();
        UUID device = mappedDevice(hardwareId);
        UUID staying = savedDevice(a, "valve").getDeviceId();
        moveAfterTheCheck(device, b);

        Answer deletion = bulkDelete(tenantAdminA, device, staying);

        assertThat(deletion.status()).as(deletion.body()).isEqualTo(200);
        JsonNode results = tree(deletion).get("results");
        assertThat(results.findValuesAsText("status")).containsExactly("SKIPPED", "DELETED");
        // The same result as for a device of another tenant
        assertThat(results.get(0)).isEqualTo(tree(bulkDelete(tenantAdminA, device)).get("results").get(0));
        assertThat(results.get(0).get("error").asText()).isEqualTo("Device not found");
        assertMovedAndUnchanged(device, hardwareId);
        assertThat(exists(staying)).isFalse();
    }

    @Test
    void newCredentialsCheckedBeforeTheMoveAreNotIssued() {
        String hardwareId = "HW-" + UUID.randomUUID();
        UUID device = mappedDevice(hardwareId);
        moveAfterTheCheck(device, b);

        Answer rotation = rotate(device, tenantAdminA);

        assertLooksLikeAnotherTenantsDevice(rotation, rotate(device, tenantAdminA));
        assertMovedAndUnchanged(device, hardwareId);
    }

    @Test
    void savingWithAnIdCheckedBeforeTheMoveIsNotMade() {
        String hardwareId = "HW-" + UUID.randomUUID();
        UUID device = mappedDevice(hardwareId);
        moveAfterTheCheck(device, b);

        Answer saved = replace(device, tenantAdminA);

        assertLooksLikeAnotherTenantsDevice(saved, replace(device, tenantAdminA));
        assertMovedAndUnchanged(device, hardwareId);
    }

    /**
     * A super admin may give any device new credentials. Only the token changes,
     * also when a copy of the device from before the move was loaded.
     */
    @Test
    void aSuperAdminsNewCredentialsDuringTheMoveKeepTheNewTenant() {
        String hardwareId = "HW-" + UUID.randomUUID();
        UUID device = mappedDevice(hardwareId);
        copyThenMoveBeforeTheChange(device);

        Answer rotation = rotate(device, superAdmin);

        assertThat(moveStatus).hasValue(201);
        assertThat(rotation.status()).as(rotation.body()).isEqualTo(200);
        String token = tree(rotation).get("accessToken").asText();
        assertThat(token).isNotEqualTo(tokenOfTheMove);
        assertThat(column("access_token", device)).isEqualTo(token);
        assertThat(column("tenant_id", device)).isEqualTo(b.toString());
        assertThat(column("device_name", device)).isEqualTo("moved");
        assertThat(tenantOfMapping(hardwareId)).isEqualTo(b.toString());
    }

    /** Sharing is checked on the device as it is once locked, not on a copy read before the move. */
    @Test
    void sharingDuringTheMoveIsNotMade() {
        String hardwareId = "HW-" + UUID.randomUUID();
        UUID device = mappedDevice(hardwareId);
        String path = "/api/v1/devices/" + device + "/share/" + UUID.randomUUID();
        copyThenMoveBeforeTheChange(device);

        Answer sharing = call("POST", path, tenantAdminA, null);

        assertThat(sharing.status()).as(sharing.body()).isEqualTo(403);
        Answer anotherTenants = call("POST", path, tenantAdminA, null);
        assertThat(anotherTenants.status()).isEqualTo(403);
        ObjectNode body = (ObjectNode) tree(sharing);
        ObjectNode expected = (ObjectNode) tree(anotherTenants);
        body.remove("timestamp");
        expected.remove("timestamp");
        assertThat(body).isEqualTo(expected);
        assertMovedAndUnchanged(device, hardwareId);
        assertThat(jdbc.queryForObject("select count(*) from device_assigned_customers where device_id = ?",
                Integer.class, device)).isZero();
    }

    /** Without a move the tenant admin's changes are made as before. */
    @Test
    void theOwnersAdminSavesRotatesAndDeletesWithoutAMove() {
        String hardwareId = "HW-" + UUID.randomUUID();
        UUID device = mappedDevice(hardwareId);
        UUID other = savedDevice(a, "valve").getDeviceId();

        assertThat(replace(device, tenantAdminA).status()).isEqualTo(201);
        assertThat(column("device_name", device)).isEqualTo("replaced");
        assertThat(tenantOfMapping(hardwareId)).isEqualTo(a.toString());

        JsonNode rotation = tree(rotate(device, tenantAdminA));
        assertThat(rotation.get("deviceId").asText()).isEqualTo(device.toString());
        assertThat(rotation.get("accessToken").asText()).isEqualTo(column("access_token", device));
        assertThat(column("tenant_id", device)).isEqualTo(a.toString());

        assertThat(delete(device, tenantAdminA).status()).isEqualTo(204);
        assertThat(tree(bulkDelete(tenantAdminA, other)).get("results").findValuesAsText("status"))
                .containsExactly("DELETED");
        assertThat(exists(device)).isFalse();
        assertThat(exists(other)).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from device_identity where hardware_id = ?",
                Integer.class, hardwareId)).isZero();
    }

    /** Without a move the owner's changes are made as before. */
    @Test
    void theOwnersChangesAreMadeWithoutAMove() {
        UUID device = savedDevice(a, "pump").getDeviceId();

        assertThat(call("PUT", "/api/v1/devices/" + device, adminA, Map.of("deviceName", "renamed")).status())
                .isEqualTo(200);
        assertThat(call("PUT", "/api/v1/devices/" + device + "/state?state=ON", adminA, null).status())
                .isEqualTo(200);
        assertThat(putIdentity(device, adminA, "HW-" + UUID.randomUUID()).status()).isEqualTo(200);
        assertThat(column("device_name", device)).isEqualTo("renamed");
        assertThat(column("state", device)).isEqualTo("ON");
    }
}
