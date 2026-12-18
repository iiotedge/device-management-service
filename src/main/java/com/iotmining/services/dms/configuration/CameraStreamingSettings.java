package com.iotmining.services.dms.configuration;

import com.iotmining.services.dms.exceptions.CameraApiException;
import com.iotmining.services.dms.exceptions.CameraProblem;
import com.iotmining.services.dms.security.CommandTokenCipher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * The two secrets of the camera endpoints. With neither set the service runs and
 * these endpoints answer 503. Half a configuration, or a value that is too weak,
 * stops the start: only one of them set, a key that is not 32 bytes in base64 or
 * is an example key, a service token shorter than 32 characters, or both values
 * the same. Messages name the setting, never its value.
 */
@Slf4j
@Component
public final class CameraStreamingSettings {

    static final int MIN_SERVICE_TOKEN_LENGTH = 32;
    private static final int KEY_BYTES = 32;

    private final CommandTokenCipher cipher;
    private final byte[] serviceToken;

    public CameraStreamingSettings(@Value("${camera.streaming.token-key:}") String tokenKey,
                                   @Value("${camera.streaming.service-token:}") String serviceToken) {
        if (tokenKey.isBlank() && serviceToken.isBlank()) {
            log.info("Camera streaming is off: CAMERA_TOKEN_KEY and DMS_INTERNAL_TOKEN are not set");
            this.cipher = null;
            this.serviceToken = null;
            return;
        }
        if (tokenKey.isBlank() || serviceToken.isBlank()) {
            throw new IllegalStateException("Set both CAMERA_TOKEN_KEY and DMS_INTERNAL_TOKEN, or neither");
        }
        String key = tokenKey.strip();
        String token = serviceToken.strip();
        if (token.length() < MIN_SERVICE_TOKEN_LENGTH) {
            throw new IllegalStateException(
                    "DMS_INTERNAL_TOKEN must have at least " + MIN_SERVICE_TOKEN_LENGTH + " characters");
        }
        if (MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            throw new IllegalStateException("CAMERA_TOKEN_KEY and DMS_INTERNAL_TOKEN must be different values");
        }
        this.cipher = new CommandTokenCipher(keyBytes(key));
        this.serviceToken = token.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] keyBytes(String tokenKey) {
        byte[] key;
        try {
            key = Base64.getDecoder().decode(tokenKey);
        } catch (IllegalArgumentException e) {
            // Without the cause: the decoder's message quotes a character of the key.
            throw new IllegalStateException("CAMERA_TOKEN_KEY must be 32 bytes in base64");
        }
        if (key.length != KEY_BYTES) {
            throw new IllegalStateException("CAMERA_TOKEN_KEY must be 32 bytes in base64");
        }
        if (isExampleKey(key)) {
            throw new IllegalStateException("CAMERA_TOKEN_KEY must be a random key, not an example key");
        }
        return key;
    }

    /** All zero, or the bytes 0x00 to 0x1f of the published test vector. */
    private static boolean isExampleKey(byte[] key) {
        boolean allZero = true;
        boolean counting = true;
        for (int i = 0; i < key.length; i++) {
            allZero &= key[i] == 0;
            counting &= key[i] == (byte) i;
        }
        return allZero || counting;
    }

    public boolean isConfigured() {
        return cipher != null;
    }

    /** @throws CameraApiException STREAMING_NOT_CONFIGURED when the feature is off */
    public CommandTokenCipher cipher() {
        if (cipher == null) {
            throw new CameraApiException(CameraProblem.STREAMING_NOT_CONFIGURED);
        }
        return cipher;
    }

    /** Takes the same time wherever the values differ. */
    public boolean isServiceToken(String candidate) {
        return serviceToken != null && candidate != null
                && MessageDigest.isEqual(serviceToken, candidate.getBytes(StandardCharsets.UTF_8));
    }
}
