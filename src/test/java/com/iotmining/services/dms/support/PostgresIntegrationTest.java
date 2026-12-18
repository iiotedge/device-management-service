package com.iotmining.services.dms.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iotmining.common.data.devices.DeviceCategory;
import com.iotmining.common.data.devices.DeviceProtocol;
import com.iotmining.common.data.devices.DeviceType;
import com.iotmining.services.dms.model.Device;
import com.iotmining.services.dms.security.Caller;
import com.iotmining.services.dms.services.DeviceService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The complete service on a random port with a real PostgreSQL, called over
 * HTTP with signed tokens. The container is shared by all subclasses.
 *
 * <p>Server and client both use 127.0.0.1. A server on all addresses can be given
 * a port that another program already has on 127.0.0.1, which then gets the calls.
 */
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=" + PostgresIntegrationTest.HOST,
        "spring.cloud.config.enabled=false",
        "eureka.client.enabled=false",
        "spring.jpa.show-sql=false",
        "dms.identity-cache.retry-after=100ms,200ms",
        "app.services.device-profile.url=http://localhost:8087"
})
public abstract class PostgresIntegrationTest {

    static final String HOST = "127.0.0.1";

    protected static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17");
    protected static final String INTERNAL_API_KEY = UUID.randomUUID().toString();
    /** For changes made by the test itself rather than by a request. */
    protected static final Caller SUPER_ADMIN_CALLER = new Caller(null, null, true);

    private static final byte[] JWT_KEY = randomBytes(32);
    private static final int CLOSED_PORT = closedPort();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Autowired
    protected ObjectMapper json;
    @Autowired
    protected JdbcTemplate jdbc;
    @Autowired
    protected DeviceService deviceService;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        POSTGRES.start();
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("jwt.secret", () -> Base64.getEncoder().encodeToString(JWT_KEY));
        registry.add("internal.api.key", () -> INTERNAL_API_KEY);
        // No Redis unless a test brings one: a port where nothing listens.
        registry.add("REDIS_HOST", () -> HOST);
        registry.add("REDIS_PORT", () -> CLOSED_PORT);
    }

    /** A port that was free a moment ago, so connecting to it is refused at once. */
    private static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ----- callers -------------------------------------------------------

    /** A token as auth-service issues it. */
    protected static String token(UUID tenantId, UUID userId, String role) {
        return Jwts.builder()
                .claims(Map.of(
                        "userId", userId,
                        "tenantId", tenantId,
                        "role", List.of(role),
                        "superAdmin", "ROLE_SUPER_ADMIN".equals(role)))
                .signWith(Keys.hmacShaKeyFor(JWT_KEY))
                .compact();
    }

    protected static String token(UUID tenantId, String role) {
        return token(tenantId, UUID.randomUUID(), role);
    }

    // ----- calls ---------------------------------------------------------

    protected record Answer(int status, String contentType, String body) {
    }

    protected Answer call(String method, String path, String token, Object body) {
        return call(method, path, token == null ? Map.of() : Map.of("Authorization", "Bearer " + token), body);
    }

    /** @param body sent as it is when it is a string, otherwise as JSON */
    protected Answer call(String method, String path, Map<String, String> headers, Object body) {
        try {
            HttpRequest.BodyPublisher publisher = body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body instanceof String s ? s : json.writeValueAsString(body));
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url(path)))
                    .method(method, publisher)
                    .header("Content-Type", "application/json");
            headers.forEach(request::header);
            HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Answer(response.statusCode(),
                    response.headers().firstValue("Content-Type").orElse(null), response.body());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    protected String url(String path) {
        return "http://" + HOST + ":" + port + path;
    }

    protected JsonNode tree(Answer answer) {
        try {
            return json.readTree(answer.body());
        } catch (IOException e) {
            throw new IllegalStateException("Not JSON: " + answer, e);
        }
    }

    // ----- data ----------------------------------------------------------

    protected Device savedDevice(UUID tenantId, String name) {
        Device device = new Device();
        device.setTenantId(tenantId);
        device.setDeviceName(name);
        device.setCategory(DeviceCategory.SENSOR);
        device.setDeviceType(DeviceType.THERMOSTAT);
        device.setProtocol(DeviceProtocol.MQTT);
        return deviceService.saveDevice(device, new Caller(tenantId, null, false));
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }
}
