package com.iotmining.services.dms.services;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iotmining.services.dms.dto.camera.CameraRequest;
import com.iotmining.services.dms.exceptions.CameraApiException;
import com.iotmining.services.dms.exceptions.CameraApiException.InvalidField;
import com.iotmining.services.dms.exceptions.CameraProblem;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class CameraRequestReaderTest {

    private static final String TOKEN = "Camera-Token-123";

    private final ObjectMapper json = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final CameraRequestReader reader = new CameraRequestReader(json, new CameraMetrics(registry));

    private static Map<String, Object> valid() {
        return new TreeMap<>(Map.of("firmwareId", "cam-0042", "groupId", "site-1", "nodeId", "gate_1",
                "commandToken", TOKEN));
    }

    private static Map<String, Object> with(String field, Object value) {
        Map<String, Object> body = valid();
        body.put(field, value);
        return body;
    }

    private CameraRequest read(Object body, boolean tokenRequired) throws IOException {
        byte[] content = body instanceof String text
                ? text.getBytes(StandardCharsets.UTF_8) : json.writeValueAsBytes(body);
        return reader.read(new ByteArrayInputStream(content), tokenRequired);
    }

    private CameraApiException refused(Object body) {
        CameraApiException e = catchThrowableOfType(() -> read(body, true), CameraApiException.class);
        assertThat(e).as("refused: %s", body).isNotNull();
        return e;
    }

    private void assertInvalid(Object body, String... pointers) {
        CameraApiException e = refused(body);
        assertThat(e.problem()).isEqualTo(CameraProblem.VALIDATION_FAILED);
        assertThat(e.invalidFields()).extracting(InvalidField::pointer).containsExactlyInAnyOrder(pointers);
    }

    // ----- accepted -------------------------------------------------------

    @Test
    void readsACompleteRequest() throws IOException {
        CameraRequest request = read("""
                {"firmwareId":"cam-0042","groupId":"site-1","nodeId":"gate-1","commandToken":"Camera-Token-123",
                 "name":" Gate ","facilityId":"f-17","subStream":true,"unknown":1,
                 "lanWhep":{"host":"camera-1.local","port":8889,"paths":{"main":"live","sub":"sub/2"}}}""", true);

        assertThat(request.getFirmwareId()).isEqualTo("cam-0042");
        assertThat(request.getCommandToken()).isEqualTo(TOKEN);
        assertThat(request.getName()).isEqualTo("Gate");
        assertThat(request.getSubStream()).isTrue();
        assertThat(request.getLanWhep().port()).isEqualTo(8889);
        assertThat(request.getLanWhep().paths().sub()).isEqualTo("sub/2");
    }

    @Test
    void blankNameAndFacilityCountAsLeftOut() throws IOException {
        Map<String, Object> body = with("name", "  ");
        body.put("facilityId", "");

        CameraRequest request = read(body, true);

        assertThat(request.getName()).isNull();
        assertThat(request.getFacilityId()).isNull();
    }

    @Test
    void theTokenCanBeLeftOutOnlyWhereOneIsStored() throws IOException {
        Map<String, Object> body = valid();
        body.remove("commandToken");

        assertThat(read(body, false).getCommandToken()).isNull();
        assertInvalid(body, "/commandToken");
    }

    @ParameterizedTest
    @ValueSource(strings = {"camera-1.local", "CAM.Local", "a.b.local", "10.0.0.1", "10.255.255.255", "172.16.0.9",
            "172.31.4.5", "192.168.1.20", "fd12:3456::1", "FC00::1"})
    void acceptsHostsOfTheLocalNetwork(String host) throws IOException {
        assertThat(read(with("lanWhep", Map.of("host", host, "port", 1)), true).getLanWhep().host()).isEqualTo(host);
    }

    // ----- refused: a rule is broken ---------------------------------------

    @Test
    void namesEveryMissingField() {
        assertInvalid("{}", "/firmwareId", "/groupId", "/nodeId", "/commandToken");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a/b", "+", "#", "a b", "a.b", "ä", "a\n",
            "12345678901234567890123456789012345678901234567890123456789012345"})
    void idsCannotHoldTopicSeparatorsOrWildcards(String id) {
        assertInvalid(with("firmwareId", id), "/firmwareId");
        assertInvalid(with("groupId", id), "/groupId");
        assertInvalid(with("nodeId", id), "/nodeId");
    }

    @Test
    void theTokenHas8To256PrintableCharacters() throws IOException {
        for (String token : new String[]{"", "1234567", "x".repeat(257), "with space", "tab\tinside", "umlaut-ä-x"}) {
            assertInvalid(with("commandToken", token), "/commandToken");
        }
        assertThat(read(with("commandToken", "12345678"), true).getCommandToken()).hasSize(8);
        assertThat(read(with("commandToken", "~".repeat(256)), true).getCommandToken()).hasSize(256);
    }

    @Test
    void nameAndFacilityAreLimited() throws IOException {
        assertInvalid(with("name", "n".repeat(101)), "/name");
        assertInvalid(with("name", "a\u0000b"), "/name");
        assertInvalid(with("facilityId", "f".repeat(65)), "/facilityId");
        assertThat(read(with("name", "n".repeat(100)), true).getName()).hasSize(100);
        assertThat(read(with("facilityId", "f".repeat(64)), true).getFacilityId()).hasSize(64);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "8.8.8.8", "127.0.0.1", "0.0.0.0", "169.254.169.254", "172.15.0.1", "172.32.0.1",
            "192.169.0.1", "10.0.0", "10.0.0.256", "010.0.0.1", "localhost", "example.com", "local", ".local",
            "camera.local.example.com", "camera.local/x", "user@camera.local", "10.0.0.1:80", "::1", "fe80::1",
            "2001:db8::1", "[fd12::1]", "::ffff:10.0.0.1", "fd12:::1", "localhost.local", "LocalHost.Local",
            "localhost.a.local"})
    void refusesHostsOutsideTheLocalNetwork(String host) {
        assertInvalid(with("lanWhep", Map.of("host", host, "port", 8889)), "/lanWhep/host");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/live", "//other-host/whep", "live/", "a//b", "/", "../x", "a/./b", "a/../b",
            "a\\b", "x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x/x"})
    void pathsAreSegmentsWithoutEmptyOnes(String path) {
        assertInvalid(with("lanWhep", Map.of("host", "a.local", "port", 1, "paths", Map.of("main", path))),
                "/lanWhep/paths/main");
    }

    @ParameterizedTest
    @ValueSource(strings = {"live", "sub/2", "cam_1/live-hd/whep", "a"})
    void acceptsPathsOfSegments(String path) throws IOException {
        assertThat(read(with("lanWhep", Map.of("host", "a.local", "port", 1, "paths", Map.of("sub", path))), true)
                .getLanWhep().paths().sub()).isEqualTo(path);
        assertThat(read(with("lanWhep", Map.of("host", "a.local", "port", 1,
                "paths", Map.of("main", "p".repeat(64)))), true).getLanWhep().paths().main()).hasSize(64);
    }

    @Test
    void checksPortAndPaths() {
        assertInvalid(with("lanWhep", Map.of()), "/lanWhep/host", "/lanWhep/port");
        assertInvalid(with("lanWhep", Map.of("host", "a.local", "port", 0)), "/lanWhep/port");
        assertInvalid(with("lanWhep", Map.of("host", "a.local", "port", 65536)), "/lanWhep/port");
        assertInvalid(with("lanWhep", Map.of("host", "a.local", "port", 1,
                "paths", Map.of("main", "a b", "sub", "a?b"))), "/lanWhep/paths/main", "/lanWhep/paths/sub");
    }

    // ----- refused: not readable ------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "\"text\"", "{", "{\"firmwareId\":"})
    void refusesWhatIsNotAJsonObject(String body) {
        assertThat(refused(body).problem()).isEqualTo(CameraProblem.MALFORMED_REQUEST);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"lanWhep\":{\"port\":\"abc\"}} | /lanWhep/port",
            "{\"subStream\":\"maybe\"}        | /subStream",
            "{\"groupId\":{\"a\":1}}          | /groupId"})
    void namesTheFieldWithTheWrongType(String body, String pointer) {
        CameraApiException e = refused(body);
        assertThat(e.problem()).isEqualTo(CameraProblem.MALFORMED_REQUEST);
        assertThat(e.invalidFields()).extracting(InvalidField::pointer).containsExactly(pointer);
    }

    @Test
    void refusesAnOversizedBody() {
        assertThat(refused(with("unknown", "x".repeat(20_000))).problem()).isEqualTo(CameraProblem.MALFORMED_REQUEST);
    }

    // ----- the token stays out of everything that can be printed -----------

    @Test
    void errorsNeverQuoteTheToken() {
        String[] bodies = {
                "{\"commandToken\":" + TOKEN + "}",
                "{\"commandToken\":\"" + TOKEN,
                "{\"commandToken\":[\"" + TOKEN + "\"]}",
                "{\"commandToken\":\"" + TOKEN + " with a space\"}",
                "{\"subStream\":\"" + TOKEN + "\"}",
                "{\"groupId\":\"/" + TOKEN + "\",\"lanWhep\":{\"host\":\"" + TOKEN + "\",\"port\":\"" + TOKEN + "\"}}",
                TOKEN};
        for (String body : bodies) {
            CameraApiException e = refused(body);
            assertThat(e).hasNoCause();
            assertThat(e.getMessage() + e.invalidFields()).doesNotContain("Camera-Token");
        }
        assertThat(registry.get("dms.camera.provisioning").tag("result", "invalid").counter().count())
                .isEqualTo(bodies.length);
    }

    @Test
    void theRequestItselfDoesNotShowTheToken() throws IOException {
        CameraRequest request = read(valid(), true);

        assertThat(request.toString()).contains("cam-0042").doesNotContain(TOKEN, "commandToken");
        assertThat(json.writeValueAsString(request)).contains("cam-0042").doesNotContain(TOKEN, "commandToken");
    }
}
