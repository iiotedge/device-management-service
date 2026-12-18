package com.iotmining.services.dms.dto.camera;

import java.util.UUID;

/**
 * What a service needs to start the camera. {@code deviceId} is the platform id,
 * {@code updatedAt} epoch milliseconds. The command token is encrypted, see CommandTokenCipher.
 */
public record CameraStreamingRecord(
        UUID deviceId,
        UUID tenantId,
        String groupId,
        String nodeId,
        String firmwareId,
        String commandTokenEnc,
        Boolean subStream,
        LanWhep lanWhep,
        long updatedAt) {
}
