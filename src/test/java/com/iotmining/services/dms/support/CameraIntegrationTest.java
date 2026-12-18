package com.iotmining.services.dms.support;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** The service with camera streaming switched on. */
public abstract class CameraIntegrationTest extends PostgresIntegrationTest {

    protected static final String CAMERAS = "/api/v1/devices/cameras";
    protected static final String SERVICE_TOKEN = UUID.randomUUID().toString();

    /** The key of the published example in contracts/, which the service refuses to use. */
    protected static final byte[] EXAMPLE_KEY = new byte[32];
    private static final byte[] TOKEN_KEY = new byte[32];

    static {
        for (int i = 0; i < EXAMPLE_KEY.length; i++) {
            EXAMPLE_KEY[i] = (byte) i;
        }
        new SecureRandom().nextBytes(TOKEN_KEY);
    }

    @DynamicPropertySource
    static void cameraProperties(DynamicPropertyRegistry registry) {
        registry.add("camera.streaming.token-key", () -> Base64.getEncoder().encodeToString(TOKEN_KEY));
        registry.add("camera.streaming.service-token", () -> SERVICE_TOKEN);
    }

    protected static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    protected static String streaming(UUID deviceId) {
        return "/api/v1/devices/" + deviceId + "/streaming";
    }

    /** A valid request for a camera of its own. */
    protected static Map<String, Object> camera() {
        String id = UUID.randomUUID().toString();
        return camera("cam-" + id, "site-" + id, "gate-1");
    }

    protected static Map<String, Object> camera(String firmwareId, String groupId, String nodeId) {
        return new LinkedHashMap<>(Map.of(
                "firmwareId", firmwareId, "groupId", groupId, "nodeId", nodeId, "commandToken", "first-token"));
    }

    protected static Map<String, Object> with(Map<String, Object> camera, String field, Object value) {
        Map<String, Object> changed = new LinkedHashMap<>(camera);
        if (value == null) {
            changed.remove(field);
        } else {
            changed.put(field, value);
        }
        return changed;
    }

    protected UUID platformId(Answer answer) {
        return UUID.fromString(tree(answer).get("platformDeviceId").asText());
    }

    protected Answer internal(String path) {
        return call("GET", path, Map.of("X-Service-Token", SERVICE_TOKEN), null);
    }

    /** What a service with the key reads from the stored value. */
    protected String storedToken(UUID deviceId) {
        return storedToken(deviceId, TOKEN_KEY);
    }

    protected String storedToken(UUID deviceId, byte[] key) {
        String stored = jdbc.queryForObject(
                "select command_token_enc from camera_streaming where device_id = ?", String.class, deviceId);
        byte[] all = Base64.getUrlDecoder().decode(stored.substring("v1:".length()));
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, all, 0, 12));
            cipher.updateAAD(deviceId.toString().getBytes(StandardCharsets.US_ASCII));
            return new String(cipher.doFinal(Arrays.copyOfRange(all, 12, all.length)), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    protected int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }
}
