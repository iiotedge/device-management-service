package com.iotmining.services.dms.dto.camera;

import java.util.Set;
import java.util.UUID;

/** The device behind a camera's own ids, and the tenants and users who may see it. */
public record CameraResolution(UUID deviceId, UUID tenantId, String name, Set<UUID> allowedIds) {
}
