package com.iotmining.services.dms.controller;

import com.iotmining.services.dms.dto.IdentityRequest;
import com.iotmining.services.dms.model.DeviceIdentity;
import com.iotmining.services.dms.security.Caller;
import com.iotmining.services.dms.services.DeviceIdentityService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/devices/{deviceId}/identity")
@RequiredArgsConstructor
public class DeviceIdentityController {

    private final DeviceIdentityService identityService;

    // Readable by whoever can read the device itself
    @GetMapping
    @PreAuthorize("@deviceSecurity.requireReadable(authentication, #deviceId)")
    public ResponseEntity<DeviceIdentity> getIdentity(@PathVariable("deviceId") UUID deviceId) {
        return identityService.findByDeviceId(deviceId)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    // Changed only by an admin or manager of the owning tenant, or a super admin.
    // Ownership is checked first: another tenant gets 404, a missing role 403.
    @PutMapping
    @PreAuthorize("@deviceSecurity.requireOwner(authentication, #deviceId) " +
            "and hasAnyRole('ADMIN', 'MANAGER', 'SUPER_ADMIN')")
    public ResponseEntity<DeviceIdentity> upsertIdentity(
            @PathVariable("deviceId") UUID deviceId,
            @Valid @RequestBody IdentityRequest payload,
            Authentication authentication) {

        DeviceIdentity saved = identityService.upsertMapping(
                deviceId,
                payload.getHardwareId(),
                payload.getIdentityType(),
                Caller.of(authentication)
        );
        return ResponseEntity.ok(saved);
    }
}