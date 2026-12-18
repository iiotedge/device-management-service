package com.iotmining.services.dms.dto.camera;

import java.util.UUID;

/** {@code platformDeviceId} is the id of the device on the platform, {@code firmwareId} the camera's own id. */
public record CameraResponse(
        UUID platformDeviceId,
        String firmwareId,
        String groupId,
        String nodeId,
        String name,
        String facilityId,
        boolean hasCommandToken,
        Boolean subStream,
        LanWhep lanWhep) {
}
