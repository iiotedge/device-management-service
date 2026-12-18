package com.iotmining.services.dms.controller;

import com.iotmining.services.dms.configuration.CameraStreamingSettings;
import com.iotmining.services.dms.dto.camera.CameraRequest;
import com.iotmining.services.dms.dto.camera.CameraResponse;
import com.iotmining.services.dms.exceptions.CameraApiException;
import com.iotmining.services.dms.exceptions.CameraProblem;
import com.iotmining.services.dms.security.Caller;
import com.iotmining.services.dms.services.CameraProvisioningService;
import com.iotmining.services.dms.services.CameraProvisioningService.Outcome;
import com.iotmining.services.dms.services.CameraRequestReader;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

/**
 * Cameras for live streaming. Only admins and managers of the owning tenant and
 * super admins get here: the filter chain in CameraSecurityConfig checks the role,
 * and so does every method of this class. The command token is write-only: no
 * answer contains it, only whether there is one.
 */
@RestController
@RequestMapping("/api/v1/devices")
@PreAuthorize("hasAnyRole('ADMIN', 'MANAGER', 'SUPER_ADMIN')")
@RequiredArgsConstructor
public class CameraController {

    private final CameraStreamingSettings settings;
    private final CameraRequestReader requestReader;
    private final CameraProvisioningService service;

    /** Runs before every method of this controller. Public, so that it also runs on the secured proxy. */
    @ModelAttribute
    public void requireConfigured() {
        if (!settings.isConfigured()) {
            throw new CameraApiException(CameraProblem.STREAMING_NOT_CONFIGURED);
        }
    }

    /** 201 for a new camera; repeating the call for a camera of the same tenant updates it and answers 200. */
    @PostMapping("/cameras")
    public ResponseEntity<CameraResponse> onboard(InputStream body, Authentication authentication) throws IOException {
        CameraRequest request = requestReader.read(body, true);
        Outcome outcome = service.onboard(Caller.of(authentication), request);
        return ResponseEntity.status(outcome.newDevice() ? HttpStatus.CREATED : HttpStatus.OK).body(outcome.camera());
    }

    @GetMapping("/{id}/streaming")
    public CameraResponse read(@PathVariable("id") String id, Authentication authentication) {
        return service.read(Caller.of(authentication), deviceId(id));
    }

    /** Without a command token the stored one stays. Name and facility are not changed here. */
    @PutMapping("/{id}/streaming")
    public CameraResponse attach(@PathVariable("id") String id, InputStream body,
                                 Authentication authentication) throws IOException {
        UUID deviceId = deviceId(id);
        return service.attach(Caller.of(authentication), deviceId, requestReader.read(body, false));
    }

    /** Ends streaming and keeps the device. Also 204 if there was no streaming record. */
    @DeleteMapping("/{id}/streaming")
    public ResponseEntity<Void> remove(@PathVariable("id") String id, Authentication authentication) {
        service.remove(Caller.of(authentication), deviceId(id));
        return ResponseEntity.noContent().build();
    }

    private static UUID deviceId(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw new CameraApiException(CameraProblem.MALFORMED_REQUEST);
        }
    }
}
