package com.iotmining.services.dms.controller;

import com.iotmining.services.dms.exceptions.CameraApiException;
import com.iotmining.services.dms.support.CameraIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Answers to requests that reach no endpoint, and the role check inside the camera controller. */
@ExtendWith(OutputCaptureExtension.class)
class ErrorAnswersTest extends CameraIntegrationTest {

    private final UUID tenant = UUID.randomUUID();
    private final String admin = token(tenant, "ROLE_ADMIN");

    @Autowired
    private CameraController cameraController;

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    private void assertError(Answer answer, int status) {
        assertError(answer.status(), answer.body(), status);
    }

    private void assertError(int actual, String body, int status) {
        assertThat(actual).as(body).isEqualTo(status);
        assertThat(body).contains("\"status\":" + status, "\"timestamp\"")
                .doesNotContain("Exception", "at org.", "at com.");
    }

    @Test
    void anUnknownPathIsNotFound(CapturedOutput output) {
        UUID camera = platformId(call("POST", CAMERAS, admin, camera()));

        assertError(call("GET", "/api/v1/no-such-thing", admin, null), 404);
        assertError(call("POST", CAMERAS + "/", token(tenant, "ROLE_USER"), camera()), 404);
        assertError(internal("/internal/v1/cameras/" + camera + "/streaming/"), 404);
        assertError(internal("/internal/v1/cameras/" + camera + "/streaming.json"), 404);
        assertThat(output.getOut()).doesNotContain("Unhandled exception");
    }

    @Test
    void anUnsupportedMethodIsNotAllowed(CapturedOutput output) throws Exception {
        UUID device = savedDevice(tenant, "pump").getDeviceId();

        HttpResponse<String> answer = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(url("/api/v1/devices/" + device)))
                        .method("PATCH", HttpRequest.BodyPublishers.ofString("{}"))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + admin).build(),
                HttpResponse.BodyHandlers.ofString());

        assertError(answer.statusCode(), answer.body(), 405);
        assertThat(answer.headers().firstValue("Allow")).hasValueSatisfying(allow -> assertThat(allow).contains("GET"));
        assertThat(output.getOut()).doesNotContain("Unhandled exception");
    }

    @Test
    void otherErrorAnswersAreUnchanged() {
        Answer missing = call("GET", "/api/v1/devices/" + UUID.randomUUID() + "/identity", admin, null);

        assertThat(missing.status()).isEqualTo(404);
        assertThat(tree(missing).get("message").asText()).isEqualTo("Device not found");
        assertThat(tree(missing).get("error").asText()).isEqualTo("Not Found");
    }

    // ----- the camera controller checks the role itself -----------------------

    private static Authentication signedIn(String role) {
        Authentication authentication = new UsernamePasswordAuthenticationToken(
                "someone", null, List.of(new SimpleGrantedAuthority(role)));
        SecurityContextHolder.getContext().setAuthentication(authentication);
        return authentication;
    }

    @Test
    void theCameraControllerRefusesOtherRolesEvenWithoutTheFilterChain() {
        String id = UUID.randomUUID().toString();
        for (String role : new String[]{"ROLE_USER", "ROLE_CAMERA_SERVICE", "ROLE_TENANT_ADMIN"}) {
            Authentication user = signedIn(role);
            assertThatThrownBy(() -> cameraController.read(id, user)).as(role)
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> cameraController.remove(id, user)).as(role)
                    .isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test
    void theCameraControllerLetsTheCameraRolesThrough() {
        String id = UUID.randomUUID().toString();
        for (String role : new String[]{"ROLE_ADMIN", "ROLE_MANAGER", "ROLE_SUPER_ADMIN"}) {
            Authentication user = signedIn(role);
            assertThatThrownBy(() -> cameraController.read(id, user)).as(role)
                    .isInstanceOf(CameraApiException.class).hasMessage("NOT_FOUND");
        }
    }
}
