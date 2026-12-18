package com.iotmining.services.dms.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotmining.services.dms.support.CameraIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class CameraOnboardingTest extends CameraIntegrationTest {

    @Autowired
    private MeterRegistry meters;

    private final UUID tenant = UUID.randomUUID();
    private final UUID otherTenant = UUID.randomUUID();
    private final String admin = token(tenant, "ROLE_ADMIN");
    private final String otherAdmin = token(otherTenant, "ROLE_ADMIN");

    private Answer onboard(String token, Map<String, Object> camera) {
        return call("POST", CAMERAS, token, camera);
    }

    private UUID onboarded(Map<String, Object> camera) {
        Answer answer = onboard(admin, camera);
        assertThat(answer.status()).as(answer.body()).isEqualTo(201);
        return platformId(answer);
    }

    private void assertProblem(Answer answer, int status, String code) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(status);
        assertThat(answer.contentType()).startsWith("application/problem+json");
        JsonNode body = tree(answer);
        assertThat(body.get("code").asText()).isEqualTo(code);
        assertThat(body.get("status").asInt()).isEqualTo(status);
        assertThat(body.get("type").asText()).endsWith("/problems/" + code.toLowerCase().replace('_', '-'));
    }

    private double counted(String result) {
        return meters.get("dms.camera.provisioning").tag("result", result).counter().count();
    }

    // ----- what the call creates -------------------------------------------

    @Test
    void createsDeviceMappingAndStreamingRecord() {
        Map<String, Object> camera = camera();
        camera.putAll(Map.of("name", "Gate", "facilityId", "f-17", "subStream", true,
                "lanWhep", Map.of("host", "camera-1.local", "port", 8889, "paths", Map.of("main", "live", "sub", "sub"))));
        double before = counted("created");

        Answer answer = onboard(admin, camera);

        assertThat(answer.status()).as(answer.body()).isEqualTo(201);
        UUID id = platformId(answer);
        Map<String, Object> expected = with(with(camera, "commandToken", null), "hasCommandToken", true);
        expected.put("platformDeviceId", id.toString());
        assertThat(tree(answer)).isEqualTo(json.valueToTree(expected));
        assertThat(tree(call("GET", streaming(id), admin, null))).isEqualTo(tree(answer));
        assertThat(counted("created")).isEqualTo(before + 1);

        Map<String, Object> device = jdbc.queryForMap("select * from devices where device_id = ?", id);
        assertThat(device).containsEntry("tenant_id", tenant).containsEntry("device_name", "Gate")
                .containsEntry("category", "CAMERA").containsEntry("device_type", "GENERIC_CAMERA")
                .containsEntry("protocol", "MQTT").containsEntry("attributes", "{\"facilityId\":\"f-17\"}");
        Map<String, Object> identity = jdbc.queryForMap("select * from device_identity where device_id = ?", id);
        assertThat(identity).containsEntry("hardware_id", camera.get("firmwareId"))
                .containsEntry("identity_type", "SN").containsEntry("is_active", true).containsEntry("tenant_id", tenant);
        Map<String, Object> record = jdbc.queryForMap("select * from camera_streaming where device_id = ?", id);
        assertThat(record).containsEntry("tenant_id", tenant).containsEntry("group_id", camera.get("groupId"))
                .containsEntry("node_id", "gate-1").containsEntry("sub_stream", true);
        assertThat((String) record.get("command_token_enc")).startsWith("v1:").doesNotContain("first-token");
        assertThat(storedToken(id)).isEqualTo("first-token");
    }

    @Test
    void optionalValuesAreLeftOutOfTheAnswer() {
        Map<String, Object> camera = camera();

        JsonNode body = tree(onboard(admin, camera));

        assertThat(body.get("name").asText()).isEqualTo(camera.get("firmwareId"));
        assertThat(body.has("facilityId")).isFalse();
        assertThat(body.has("subStream")).isFalse();
        assertThat(body.has("lanWhep")).isFalse();
    }

    @Test
    void theTenantComesFromTheTokenOnly() {
        Map<String, Object> camera = with(camera(), "tenantId", otherTenant);

        Answer answer = call("POST", CAMERAS,
                Map.of("Authorization", "Bearer " + admin, "X-Tenant-ID", otherTenant.toString()), camera);

        assertThat(answer.status()).isEqualTo(201);
        assertThat(jdbc.queryForObject("select tenant_id from devices where device_id = ?", UUID.class,
                platformId(answer))).isEqualTo(tenant);
    }

    // ----- repeating the call ----------------------------------------------

    @Test
    void repeatingTheCallKeepsTheIdAndReplacesTheValues() {
        Map<String, Object> camera = with(with(camera(), "name", "Gate"), "subStream", true);
        UUID id = onboarded(camera);
        double before = counted("updated");

        Map<String, Object> again = with(with(camera, "commandToken", "second-token"), "nodeId", "gate-2");
        again.put("name", "Main gate");
        again.remove("subStream");
        Answer answer = onboard(admin, again);

        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(platformId(answer)).isEqualTo(id);
        assertThat(tree(answer).get("nodeId").asText()).isEqualTo("gate-2");
        assertThat(tree(answer).get("name").asText()).isEqualTo("Main gate");
        assertThat(tree(answer).has("subStream")).isFalse();
        assertThat(storedToken(id)).isEqualTo("second-token");
        assertThat(counted("updated")).isEqualTo(before + 1);
        assertThat(count("select count(*) from devices where tenant_id = ?", tenant)).isEqualTo(1);
        assertThat(count("select count(*) from device_identity where device_id = ?", id)).isEqualTo(1);
    }

    @Test
    void aRepeatWithoutNameOrFacilityKeepsThem() {
        Map<String, Object> camera = camera();
        camera.putAll(Map.of("name", "Gate", "facilityId", "f-17"));
        UUID id = onboarded(camera);

        JsonNode body = tree(onboard(admin, with(with(camera, "name", null), "facilityId", null)));

        assertThat(body.get("platformDeviceId").asText()).isEqualTo(id.toString());
        assertThat(body.get("name").asText()).isEqualTo("Gate");
        assertThat(body.get("facilityId").asText()).isEqualTo("f-17");
    }

    // ----- roles and tenants -----------------------------------------------

    @ParameterizedTest
    @CsvSource({"ROLE_ADMIN,201", "ROLE_MANAGER,201", "ROLE_SUPER_ADMIN,201", "ROLE_USER,403"})
    void onboardingNeedsARole(String role, int expected) {
        Answer answer = onboard(token(tenant, role), camera());

        assertThat(answer.status()).as(answer.body()).isEqualTo(expected);
        if (expected == 403) {
            assertProblem(answer, 403, "FORBIDDEN");
        }
    }

    @ParameterizedTest
    @CsvSource({"ROLE_ADMIN,200", "ROLE_MANAGER,200", "ROLE_SUPER_ADMIN,200", "ROLE_USER,403"})
    void theOwnerNeedsARoleForTheRecord(String role, int expected) {
        Map<String, Object> camera = camera();
        UUID id = onboarded(camera);
        String token = token(tenant, role);

        assertThat(call("GET", streaming(id), token, null).status()).isEqualTo(expected);
        assertThat(call("PUT", streaming(id), token, camera).status()).isEqualTo(expected);
        assertThat(call("DELETE", streaming(id), token, null).status()).isEqualTo(expected == 200 ? 204 : expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROLE_ADMIN", "ROLE_MANAGER"})
    void anotherTenantGets404EvenForSharedAndPublicDevices(String role) {
        Map<String, Object> camera = camera();
        UUID id = onboarded(camera);
        jdbc.update("update devices set is_public = true where device_id = ?", id);
        jdbc.update("insert into device_assigned_customers (device_id, assigned_customer_id) values (?, ?)",
                id, otherTenant.toString());
        String token = token(otherTenant, role);

        for (UUID device : new UUID[]{id, UUID.randomUUID()}) {
            assertProblem(call("GET", streaming(device), token, null), 404, "NOT_FOUND");
            assertProblem(call("PUT", streaming(device), token, camera()), 404, "NOT_FOUND");
            assertProblem(call("DELETE", streaming(device), token, null), 404, "NOT_FOUND");
        }
        assertThat(tree(call("GET", streaming(id), admin, null)).get("groupId").asText())
                .isEqualTo(camera.get("groupId"));
    }

    @Test
    void aSuperAdminCanChangeEveryRecord() {
        UUID id = onboarded(camera());
        String superAdmin = token(otherTenant, "ROLE_SUPER_ADMIN");
        Map<String, Object> changed = camera();

        Answer answer = call("PUT", streaming(id), superAdmin, changed);

        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select tenant_id from camera_streaming where device_id = ?", UUID.class, id))
                .as("stays with the owner of the device").isEqualTo(tenant);
        assertThat(call("DELETE", streaming(id), superAdmin, null).status()).isEqualTo(204);
    }

    @Test
    void withoutAUserTokenNothingIsReachable() {
        UUID id = onboarded(camera());
        Map<String, String> serviceKey = Map.of("X-Internal-API-Key", INTERNAL_API_KEY);
        Map<String, String> serviceToken = Map.of("X-Service-Token", SERVICE_TOKEN);

        assertProblem(onboard(null, camera()), 401, "UNAUTHENTICATED");
        assertProblem(onboard("not-a-token", camera()), 401, "UNAUTHENTICATED");
        assertProblem(call("GET", streaming(id), (String) null, null), 401, "UNAUTHENTICATED");
        assertProblem(call("GET", streaming(id), serviceToken, null), 401, "UNAUTHENTICATED");
        assertProblem(call("GET", streaming(id), serviceKey, null), 403, "FORBIDDEN");
        assertProblem(call("POST", CAMERAS, serviceKey, camera()), 403, "FORBIDDEN");
    }

    // ----- conflicts ---------------------------------------------------------

    @Test
    void aCameraOfAnotherTenantIsRefusedWithoutSayingWhose() {
        Map<String, Object> camera = camera();
        UUID id = onboarded(camera);
        double before = counted("conflict");

        Answer sameFirmwareId = onboard(otherAdmin, with(camera(), "firmwareId", camera.get("firmwareId")));
        Answer samePair = onboard(otherAdmin, with(camera, "firmwareId", unique("cam")));

        for (Answer answer : new Answer[]{sameFirmwareId, samePair}) {
            assertProblem(answer, 409, "ALREADY_CLAIMED");
            assertThat(answer.body()).doesNotContain(id.toString(), tenant.toString(), (String) camera.get("groupId"));
        }
        assertThat(counted("conflict")).isEqualTo(before + 2);
        assertThat(count("select count(*) from devices where tenant_id = ?", otherTenant)).isZero();
        assertThat(storedToken(id)).isEqualTo("first-token");
    }

    @Test
    void thePairOfAnotherCameraOfTheSameTenantIsRefusedToo() {
        Map<String, Object> camera = camera();
        onboarded(camera);

        assertProblem(onboard(admin, with(camera, "firmwareId", unique("cam"))), 409, "ALREADY_CLAIMED");
        assertThat(onboard(admin, with(with(camera, "firmwareId", unique("cam")), "nodeId", "gate-2")).status())
                .isEqualTo(201);
    }

    @Test
    void aCameraCanMoveToAnotherTenantOnceItsDeviceIsDeleted() {
        Map<String, Object> camera = camera();
        UUID id = onboarded(camera);
        assertProblem(onboard(otherAdmin, camera), 409, "ALREADY_CLAIMED");

        deviceService.deleteDevice(id, SUPER_ADMIN_CALLER);

        assertThat(onboard(otherAdmin, camera).status()).isEqualTo(201);
    }

    // ----- attaching to an existing device -----------------------------------

    @Test
    void streamingCanBeAttachedToAnExistingDevice() {
        UUID id = savedDevice(tenant, "old camera").getDeviceId();
        Map<String, Object> camera = with(camera(), "name", "ignored");
        assertProblem(call("GET", streaming(id), admin, null), 404, "NOT_FOUND");

        Answer withoutToken = call("PUT", streaming(id), admin, with(camera, "commandToken", null));
        assertProblem(withoutToken, 422, "VALIDATION_FAILED");
        assertThat(tree(withoutToken).at("/errors/0/pointer").asText()).isEqualTo("/commandToken");
        assertThat(count("select count(*) from device_identity where device_id = ?", id)).as("rolled back").isZero();

        Answer attached = call("PUT", streaming(id), admin, camera);
        assertThat(attached.status()).as(attached.body()).isEqualTo(200);
        assertThat(platformId(attached)).isEqualTo(id);
        assertThat(tree(attached).get("name").asText()).isEqualTo("old camera");

        Answer changed = call("PUT", streaming(id), admin,
                with(with(camera, "commandToken", null), "nodeId", "gate-9"));
        assertThat(changed.status()).isEqualTo(200);
        assertThat(tree(changed).get("nodeId").asText()).isEqualTo("gate-9");
        assertThat(storedToken(id)).as("kept").isEqualTo("first-token");
    }

    @Test
    void aReplacedCameraFreesItsFirmwareId() {
        Map<String, Object> first = camera();
        UUID gate = onboarded(first);
        Map<String, Object> second = with(first, "firmwareId", unique("cam"));

        assertThat(call("PUT", streaming(gate), admin, second).status()).isEqualTo(200);
        assertThat(call("PUT", streaming(gate), admin, first).status()).as("and back").isEqualTo(200);
        assertThat(call("PUT", streaming(gate), admin, second).status()).isEqualTo(200);
        assertThat(count("select count(*) from device_identity where device_id = ? and is_active", gate)).isEqualTo(1);

        Map<String, Object> elsewhere = with(camera(), "firmwareId", first.get("firmwareId"));
        Answer reused = onboard(admin, elsewhere);
        assertThat(reused.status()).as(reused.body()).isEqualTo(201);
        assertThat(platformId(reused)).isNotEqualTo(gate);

        assertProblem(onboard(otherAdmin, with(camera(), "firmwareId", first.get("firmwareId"))), 409, "ALREADY_CLAIMED");
        assertProblem(call("PUT", streaming(gate), admin, first), 409, "ALREADY_CLAIMED");
    }

    // ----- ending ------------------------------------------------------------

    @Test
    void streamingCanEndWhileTheDeviceStays() {
        Map<String, Object> camera = camera();
        UUID id = onboarded(camera);

        assertThat(call("DELETE", streaming(id), admin, null).status()).isEqualTo(204);
        assertThat(call("DELETE", streaming(id), admin, null).status()).as("nothing left to end").isEqualTo(204);

        assertProblem(call("GET", streaming(id), admin, null), 404, "NOT_FOUND");
        assertThat(call("GET", "/api/v1/devices/" + id, admin, null).status()).isEqualTo(200);
        Answer again = onboard(admin, camera);
        assertThat(again.status()).as("same firmware id, same device").isEqualTo(200);
        assertThat(platformId(again)).isEqualTo(id);
    }

    @Test
    void deletingTheDeviceDeletesTheRecord() {
        UUID viaApi = onboarded(camera());
        UUID viaSql = onboarded(camera());

        assertThat(call("DELETE", "/api/v1/devices/" + viaApi, token(tenant, "ROLE_SUPER_ADMIN"), null).status())
                .isEqualTo(204);
        jdbc.update("delete from device_identity where device_id = ?", viaSql);
        jdbc.update("delete from devices where device_id = ?", viaSql);

        for (UUID id : new UUID[]{viaApi, viaSql}) {
            assertThat(count("select count(*) from devices where device_id = ?", id)).isZero();
            assertThat(count("select count(*) from device_identity where device_id = ?", id)).isZero();
            assertThat(count("select count(*) from camera_streaming where device_id = ?", id)).isZero();
        }
    }

    // ----- errors ------------------------------------------------------------

    @Test
    void brokenRulesAnswer422AndNameTheField() {
        double before = counted("invalid");

        Answer answer = onboard(admin, with(with(camera(), "groupId", "a/b"), "commandToken", "short"));

        assertProblem(answer, 422, "VALIDATION_FAILED");
        assertThat(tree(answer).get("errors").findValuesAsText("pointer"))
                .containsExactly("/groupId", "/commandToken");
        assertThat(answer.body()).doesNotContain("a/b", "\"short\"");
        assertThat(counted("invalid")).isEqualTo(before + 1);
    }

    @Test
    void unreadableRequestsAnswer400() {
        assertProblem(call("POST", CAMERAS, admin, "{"), 400, "MALFORMED_REQUEST");
        assertProblem(call("POST", CAMERAS, admin, null), 400, "MALFORMED_REQUEST");
        for (String method : new String[]{"GET", "DELETE", "PUT"}) {
            assertProblem(call(method, "/api/v1/devices/no-uuid/streaming", admin, camera()), 400, "MALFORMED_REQUEST");
        }
    }

    // ----- at the same time --------------------------------------------------

    /** Starts all calls at the same moment, many times, so that they overlap in the database. */
    private List<Answer> together(List<Callable<Answer>> calls) throws Exception {
        CyclicBarrier start = new CyclicBarrier(calls.size());
        try (ExecutorService pool = Executors.newFixedThreadPool(calls.size())) {
            List<Future<Answer>> running = new ArrayList<>();
            for (Callable<Answer> call : calls) {
                running.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            List<Answer> answers = new ArrayList<>();
            for (Future<Answer> answer : running) {
                answers.add(answer.get());
            }
            return answers;
        }
    }

    private static List<Integer> statuses(List<Answer> answers) {
        return answers.stream().map(Answer::status).sorted().toList();
    }

    @Test
    void twoPhonesOfOneTenantOnboardOneCamera() throws Exception {
        for (int round = 0; round < 25; round++) {
            Map<String, Object> camera = camera();
            List<Answer> answers = together(List.of(() -> onboard(admin, camera), () -> onboard(admin, camera)));

            assertThat(statuses(answers)).as("%s", answers).containsExactly(200, 201);
            assertThat(platformId(answers.get(0))).isEqualTo(platformId(answers.get(1)));
        }
        assertThat(count("select count(*) from devices where tenant_id = ?", tenant)).isEqualTo(25);
    }

    @Test
    void twoTenantsClaimOneCamera() throws Exception {
        for (int round = 0; round < 25; round++) {
            Map<String, Object> camera = camera();
            List<Answer> answers = together(List.of(() -> onboard(admin, camera), () -> onboard(otherAdmin, camera)));

            assertThat(statuses(answers)).as("%s", answers).containsExactly(201, 409);
        }
        assertThat(count("select count(*) from devices where tenant_id in (?, ?)", tenant, otherTenant)).isEqualTo(25);
    }

    @Test
    void twoCamerasClaimOnePair() throws Exception {
        for (int round = 0; round < 25; round++) {
            Map<String, Object> camera = camera();
            List<Answer> answers = together(Stream.of("a", "b", "c")
                    .map(id -> with(camera, "firmwareId", unique(id)))
                    .<Callable<Answer>>map(request -> () -> onboard(admin, request)).toList());

            assertThat(statuses(answers)).as("%s", answers).containsExactly(201, 409, 409);
        }
        assertThat(count("select count(*) from devices where tenant_id = ?", tenant)).isEqualTo(25);
    }

    @Test
    void simultaneousChangesLeaveOneActiveMapping() throws Exception {
        UUID device = onboarded(camera());
        for (int round = 0; round < 25; round++) {
            List<Answer> answers = together(List.of(
                    () -> call("PUT", streaming(device), admin, camera()),
                    () -> call("PUT", streaming(device), admin, camera()),
                    () -> call("PUT", streaming(device), admin, camera())));

            assertThat(statuses(answers)).as("%s", answers).containsExactly(200, 200, 200);
            assertThat(count("select count(*) from device_identity where device_id = ? and is_active", device)).isEqualTo(1);
        }
    }

    @Test
    void aDeviceCanBeDeletedWhileItsCameraIsChanged() throws Exception {
        String superAdmin = token(tenant, "ROLE_SUPER_ADMIN");
        for (int round = 0; round < 40; round++) {
            Map<String, Object> camera = camera();
            UUID id = onboarded(camera);
            List<Answer> answers = together(List.of(
                    () -> call("DELETE", "/api/v1/devices/" + id, superAdmin, null),
                    () -> call("PUT", streaming(id), admin, with(camera, "nodeId", "gate-2"))));

            assertThat(answers.get(0).status()).as("%s", answers).isEqualTo(204);
            assertThat(answers.get(1).status()).as("%s", answers).isIn(200, 404);
            for (String table : new String[]{"devices", "device_identity", "camera_streaming"}) {
                assertThat(count("select count(*) from " + table + " where device_id = ?", id)).as(table).isZero();
            }
        }
    }
}
