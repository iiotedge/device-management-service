package com.iotmining.services.dms.security;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Encrypts camera command tokens with AES-256-GCM. The result is
 * {@code "v1:" + base64url(nonce[12] | ciphertext | tag[16])} without padding.
 * The platform device id in lower case is authenticated with it, so a value
 * copied to another device does not decrypt. This service never needs the plain
 * token again and has no code to decrypt it.
 */
public final class CommandTokenCipher {

    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final String VERSION = "v1:";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKey key;
    private final Supplier<byte[]> nonces;

    public CommandTokenCipher(byte[] key) {
        this(key, CommandTokenCipher::randomNonce);
    }

    /** A nonce must never be used twice with the same key; only a test with a known result chooses it. */
    CommandTokenCipher(byte[] key, Supplier<byte[]> nonces) {
        if (key.length != KEY_BYTES) {
            throw new IllegalArgumentException("The key must have " + KEY_BYTES + " bytes");
        }
        this.key = new SecretKeySpec(key, "AES");
        this.nonces = nonces;
    }

    public String encrypt(UUID deviceId, String commandToken) {
        try {
            byte[] nonce = nonces.get();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(deviceId.toString().getBytes(StandardCharsets.US_ASCII));
            byte[] encrypted = cipher.doFinal(commandToken.getBytes(StandardCharsets.UTF_8));

            byte[] all = new byte[nonce.length + encrypted.length];
            System.arraycopy(nonce, 0, all, 0, nonce.length);
            System.arraycopy(encrypted, 0, all, nonce.length, encrypted.length);
            return VERSION + Base64.getUrlEncoder().withoutPadding().encodeToString(all);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not encrypt the command token", e);
        }
    }

    private static byte[] randomNonce() {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        return nonce;
    }
}
