package com.iotmining.services.dms.services;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** Counter {@code dms_camera_provisioning_total{result=...}}: how requests to onboard or change a camera ended. */
@Component
public class CameraMetrics {

    private final Counter created;
    private final Counter updated;
    private final Counter conflict;
    private final Counter invalid;

    public CameraMetrics(MeterRegistry registry) {
        this.created = counter(registry, "created");
        this.updated = counter(registry, "updated");
        this.conflict = counter(registry, "conflict");
        this.invalid = counter(registry, "invalid");
    }

    private static Counter counter(MeterRegistry registry, String result) {
        return Counter.builder("dms.camera.provisioning")
                .description("Requests to onboard a camera or to change its streaming data")
                .tag("result", result)
                .register(registry);
    }

    public void created() {
        created.increment();
    }

    public void updated() {
        updated.increment();
    }

    public void conflict() {
        conflict.increment();
    }

    public void invalid() {
        invalid.increment();
    }
}
