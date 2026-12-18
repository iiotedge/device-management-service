package com.iotmining.services.dms.controller;

import com.iotmining.services.dms.dto.camera.CameraResolution;
import com.iotmining.services.dms.dto.camera.CameraStreamingRecord;
import com.iotmining.services.dms.exceptions.CameraApiException;
import com.iotmining.services.dms.exceptions.CameraProblem;
import com.iotmining.services.dms.security.ServiceTokenFilter;
import com.iotmining.services.dms.services.CameraProvisioningService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Camera reads for other services, with the header X-Service-Token. For callers,
 * 404 always and only means that there is no such camera.
 */
@RestController
@RequestMapping("/internal/v1/cameras")
@PreAuthorize("hasRole('" + ServiceTokenFilter.ROLE + "')")
@RequiredArgsConstructor
public class InternalCameraController {

    private final CameraProvisioningService service;

    /** Ids that are not UUIDs exist outside this service, so here they are simply unknown. */
    @GetMapping("/{deviceId}/streaming")
    public CameraStreamingRecord streaming(@PathVariable("deviceId") String deviceId) {
        UUID id;
        try {
            id = UUID.fromString(deviceId);
        } catch (IllegalArgumentException e) {
            throw notFound();
        }
        return service.findRecord(id).orElseThrow(InternalCameraController::notFound);
    }

    @GetMapping("/resolve")
    public CameraResolution resolve(@RequestParam("groupId") String groupId,
                                    @RequestParam("nodeId") String nodeId,
                                    @RequestParam("firmwareId") String firmwareId) {
        return service.resolve(groupId, nodeId, firmwareId).orElseThrow(InternalCameraController::notFound);
    }

    private static CameraApiException notFound() {
        return new CameraApiException(CameraProblem.NOT_FOUND);
    }
}
