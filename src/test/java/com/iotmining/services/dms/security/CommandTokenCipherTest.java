package com.iotmining.services.dms.security;

import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CommandTokenCipherTest {

    private static final UUID DEVICE = UUID.fromString("3F2504E0-4F89-41D3-9A0C-0305E82C3301");
    private static final String TOKEN = "example-camera-token-01";

    /** A public test key, never used anywhere else. */
    private static final byte[] KEY = bytes(0x00, 32);

    /** The services that decrypt have the same example in their tests. */
    @Test
    void matchesTheSharedExample() {
        CommandTokenCipher cipher = new CommandTokenCipher(KEY, () -> bytes(0xa0, 12));

        assertThat(cipher.encrypt(DEVICE, TOKEN))
                .isEqualTo("v1:oKGio6Slpqeoqaqrg2AdQDWnZ5IBBOq2dRvtqh_HPH6_h3OU882VLL2h-AkfAAHJ3n3M");
    }

    @Test
    void usesANewNonceEveryTimeAndStaysReadable() throws Exception {
        CommandTokenCipher cipher = new CommandTokenCipher(KEY);

        String first = cipher.encrypt(DEVICE, TOKEN);
        String second = cipher.encrypt(DEVICE, TOKEN);

        assertThat(first).isNotEqualTo(second).startsWith("v1:").doesNotContain("=", TOKEN);
        assertThat(decrypt(first, DEVICE)).isEqualTo(TOKEN);
        assertThat(decrypt(second, DEVICE)).isEqualTo(TOKEN);
    }

    @Test
    void theValueOfOneDeviceDoesNotDecryptForAnother() {
        String encrypted = new CommandTokenCipher(KEY).encrypt(DEVICE, TOKEN);

        assertThatThrownBy(() -> decrypt(encrypted, UUID.randomUUID()))
                .isInstanceOf(javax.crypto.AEADBadTagException.class);
    }

    @Test
    void theLongestTokenFitsTheColumn() {
        assertThat(new CommandTokenCipher(KEY).encrypt(DEVICE, "x".repeat(256))).hasSizeLessThanOrEqualTo(512);
    }

    private static String decrypt(String value, UUID deviceId) throws Exception {
        byte[] all = Base64.getUrlDecoder().decode(value.substring("v1:".length()));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(KEY, "AES"), new GCMParameterSpec(128, all, 0, 12));
        cipher.updateAAD(deviceId.toString().getBytes(StandardCharsets.US_ASCII));
        return new String(cipher.doFinal(Arrays.copyOfRange(all, 12, all.length)), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(int first, int count) {
        byte[] bytes = new byte[count];
        for (int i = 0; i < count; i++) {
            bytes[i] = (byte) (first + i);
        }
        return bytes;
    }
}
