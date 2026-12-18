package com.iotmining.services.dms.configuration;

import com.iotmining.services.dms.exceptions.CameraApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.security.SecureRandom;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CameraStreamingSettingsTest {

    private static final String KEY = Base64.getEncoder().encodeToString(randomBytes(32));
    private static final String SERVICE_TOKEN = "service-token-for-tests-" + "x".repeat(9);

    private static byte[] randomBytes(int count) {
        byte[] bytes = new byte[count];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    private static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Test
    void withoutBothValuesTheFeatureIsOff() {
        CameraStreamingSettings settings = new CameraStreamingSettings("", " ");

        assertThat(settings.isConfigured()).isFalse();
        assertThat(settings.isServiceToken("")).isFalse();
        assertThat(settings.isServiceToken(null)).isFalse();
        assertThatThrownBy(settings::cipher).isInstanceOf(CameraApiException.class)
                .hasMessage("STREAMING_NOT_CONFIGURED");
    }

    @Test
    void withBothValuesTheFeatureIsOn() {
        CameraStreamingSettings settings = new CameraStreamingSettings(KEY, SERVICE_TOKEN + "\n");

        assertThat(settings.isConfigured()).isTrue();
        assertThat(settings.cipher()).isNotNull();
        assertThat(settings.isServiceToken(SERVICE_TOKEN)).isTrue();
        assertThat(settings.isServiceToken(SERVICE_TOKEN + "x")).isFalse();
        assertThat(settings.isServiceToken("")).isFalse();
        assertThat(settings.isServiceToken(null)).isFalse();
    }

    @Test
    void onlyOneValueStopsTheStart() {
        assertThatThrownBy(() -> new CameraStreamingSettings(KEY, ""))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(KEY);
        assertThatThrownBy(() -> new CameraStreamingSettings("", SERVICE_TOKEN))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(SERVICE_TOKEN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not base64!", "c2hvcnQ=",
            "AAAAAAAAAAAAAAAAAAAAAA==", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=="})
    void aKeyOfTheWrongLengthOrFormStopsTheStart(String key) {
        assertThatThrownBy(() -> new CameraStreamingSettings(key, SERVICE_TOKEN))
                .isInstanceOf(IllegalStateException.class)
                .hasNoCause()
                .hasMessageContaining("CAMERA_TOKEN_KEY")
                .hasMessageNotContaining(key);
    }

    @Test
    void anExampleKeyStopsTheStart() {
        byte[] counting = new byte[32];
        for (int i = 0; i < counting.length; i++) {
            counting[i] = (byte) i;
        }
        for (String key : new String[]{base64(new byte[32]), base64(counting)}) {
            assertThatThrownBy(() -> new CameraStreamingSettings(key, SERVICE_TOKEN))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("CAMERA_TOKEN_KEY")
                    .hasMessageNotContaining(key);
        }
    }

    @Test
    void theServiceTokenNeedsAtLeast32Characters() {
        String shortToken = "t".repeat(31);

        assertThatThrownBy(() -> new CameraStreamingSettings(KEY, shortToken))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DMS_INTERNAL_TOKEN")
                .hasMessageNotContaining(shortToken);
        assertThatThrownBy(() -> new CameraStreamingSettings(KEY, " " + shortToken + "\n"))
                .as("surrounding spaces do not count").isInstanceOf(IllegalStateException.class);
        assertThat(new CameraStreamingSettings(KEY, "t".repeat(32)).isServiceToken("t".repeat(32))).isTrue();
    }

    @Test
    void keyAndServiceTokenMustDiffer() {
        assertThatThrownBy(() -> new CameraStreamingSettings(KEY, KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CAMERA_TOKEN_KEY")
                .hasMessageContaining("DMS_INTERNAL_TOKEN")
                .hasMessageNotContaining(KEY);
        assertThatThrownBy(() -> new CameraStreamingSettings(KEY + " ", "\t" + KEY))
                .isInstanceOf(IllegalStateException.class);
    }
}
