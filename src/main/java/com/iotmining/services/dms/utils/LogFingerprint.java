package com.iotmining.services.dms.utils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * A short stand-in for a value that is not written to the logs, such as a hardware
 * id. The same value gets the same fingerprint until the service restarts; the
 * value cannot be worked out from it.
 */
public final class LogFingerprint {

    private static final String ALGORITHM = "HmacSHA256";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final SecretKeySpec KEY = new SecretKeySpec(randomKey(), ALGORITHM);

    private LogFingerprint() {
    }

    private static byte[] randomKey() {
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        return key;
    }

    /** {@code #} and eight hex digits, or {@code -} for null. */
    public static String of(String value) {
        if (value == null) {
            return "-";
        }
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(KEY);
            byte[] digest = mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
            return "#" + HexFormat.of().formatHex(digest, 0, 4);
        } catch (GeneralSecurityException e) {
            return "#?";
        }
    }
}
