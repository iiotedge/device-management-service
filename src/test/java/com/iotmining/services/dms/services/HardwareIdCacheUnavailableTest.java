package com.iotmining.services.dms.services;

import com.iotmining.services.dms.support.PostgresIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Without Redis every change still succeeds; the missed deletes are tried again,
 * logged without the hardware ids, and counted.
 */
@ExtendWith(OutputCaptureExtension.class)
class HardwareIdCacheUnavailableTest extends PostgresIntegrationTest {

    @Autowired
    private MeterRegistry meters;

    private double deletes(String result) {
        return meters.get("dms.identity.cache.deletes").tag("result", result).counter().count();
    }

    @Test
    void changesSucceedAndTheMissIsLoggedAndCounted(CapturedOutput output) throws Exception {
        UUID tenant = UUID.randomUUID();
        String admin = token(tenant, "ROLE_ADMIN");
        UUID device = savedDevice(tenant, "pump").getDeviceId();
        String old = "HW-" + UUID.randomUUID();
        double failedBefore = deletes("failed");
        double droppedBefore = deletes("dropped");

        for (String hardwareId : new String[]{old, "HW-" + UUID.randomUUID()}) {
            assertThat(call("PUT", "/api/v1/devices/" + device + "/identity", admin,
                    Map.of("hardwareId", hardwareId, "identityType", "SN")).status()).isEqualTo(200);
        }
        assertThat(call("DELETE", "/api/v1/devices/" + device, token(tenant, "ROLE_SUPER_ADMIN"), null).status())
                .isEqualTo(204);

        // The device entry, deleted at once and again shortly after, three attempts each.
        String deviceKey = "[device:" + device + "]";
        String givenUp = "Delete of " + deviceKey + " dropped, no attempt left";
        long end = System.currentTimeMillis() + 10_000;
        while (output.getOut().split(java.util.regex.Pattern.quote(givenUp), -1).length < 3
                && System.currentTimeMillis() < end) {
            Thread.sleep(25);
        }
        assertThat(output.getOut()).containsSubsequence(
                "Redis delete failed for " + deviceKey + " (attempt 1 of 3)",
                "Redis delete failed for " + deviceKey + " (attempt 3 of 3)", givenUp, givenUp);
        assertThat(deletes("failed")).isGreaterThanOrEqualTo(failedBefore + 6);
        assertThat(deletes("dropped")).isGreaterThanOrEqualTo(droppedBefore + 2);
        assertThat(output.getOut()).contains("hardware_to_uuid::#").doesNotContain(old);
        assertThat(deviceService.getDeviceById(device)).isNull();
    }
}
