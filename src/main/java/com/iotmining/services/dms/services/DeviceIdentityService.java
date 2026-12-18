package com.iotmining.services.dms.services;

import com.iotmining.services.dms.exceptions.DeviceNotFoundException;
import com.iotmining.services.dms.model.Device;
import com.iotmining.services.dms.model.DeviceIdentity;
import com.iotmining.services.dms.repository.DeviceIdentityRepository;
import com.iotmining.services.dms.repository.DeviceRepository;
import com.iotmining.services.dms.security.Caller;
import com.iotmining.services.dms.utils.LogFingerprint;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@Slf4j
@RequiredArgsConstructor
public class DeviceIdentityService {

    /** Former mappings kept per device; older ones are removed. */
    static final int KEPT_FORMER_MAPPINGS = 5;

    private final DeviceIdentityRepository identityRepository;
    private final DeviceRepository deviceRepository;
    private final HardwareIdCache hardwareIdCache;

    /**
     * What a claim did: the active mapping, or the device that keeps the hardware id
     * (and then nothing was changed).
     */
    public record Claim(DeviceIdentity mapping, UUID heldBy) {
        public boolean granted() {
            return mapping != null;
        }
    }

    /**
     * -------------------------------------------------------------------
     * THE HOT PATH (Used by Ingestion Pipeline / MQTT Interceptors)
     * -------------------------------------------------------------------
     * Resolves a physical hardware ID to an internal System UUID.
     * Not cached here: the ingestion service keeps its own copy in Redis, which
     * HardwareIdCache clears whenever a mapping changes.
     */
    @Transactional(readOnly = true)
    public Optional<UUID> resolveDeviceId(String hardwareId) {
        log.trace("[IdentityService] Cache miss. Resolving Hardware ID [{}] against Database", LogFingerprint.of(hardwareId));
        return identityRepository.findDeviceIdByHardwareId(hardwareId);
    }

    /**
     * -------------------------------------------------------------------
     * UI READ PATH (Used by React Frontend Panel)
     * -------------------------------------------------------------------
     */
    @Transactional(readOnly = true)
    public Optional<DeviceIdentity> findByDeviceId(UUID deviceId) {
//        return identityRepository.findByDevice_DeviceId(deviceId);
        return identityRepository.findByDevice_DeviceIdAndActiveTrue(deviceId);
    }

    /**
     * -------------------------------------------------------------------
     * UI WRITE PATH (Used by Admins to map new hardware to existing digital twins)
     * -------------------------------------------------------------------
     */
//    @Transactional
//    public DeviceIdentity upsertMapping(UUID deviceId, String newHardwareId, String identityType) {
//        log.info("[IdentityService] Upserting mapping for Device [{}] -> Hardware ID [{}]", deviceId, newHardwareId);
//
//        // 1. Verify the System Device actually exists
//        Device device = deviceRepository.findById(deviceId)
//                .orElseThrow(() -> new IllegalArgumentException("Device UUID not found: " + deviceId));
//
//        // 2. Find existing mapping to see if we are Updating or Creating
//        Optional<DeviceIdentity> existingOpt = identityRepository.findByDevice_DeviceId(deviceId);
//
//        DeviceIdentity identity;
//        if (existingOpt.isPresent()) {
//            identity = existingOpt.get();
//
//            // If the hardware ID actually changed, we MUST evict the OLD id from the Redis cache
//            String oldHardwareId = identity.getHardwareId();
//            if (!oldHardwareId.equals(newHardwareId)) {
//                evictCache(oldHardwareId);
//            }
//        } else {
//            identity = new DeviceIdentity();
//            identity.setDevice(device);
//            identity.setTenantId(device.getTenantId()); // Inherit tenant from device
//        }
//
//        // 3. Apply new values
//        identity.setHardwareId(newHardwareId);
//        identity.setIdentityType(identityType != null ? identityType.toUpperCase() : "UNKNOWN");
//
//        // 4. Save (Catches unique constraint violations if another device already claimed this IMEI)
//        try {
//            DeviceIdentity saved = identityRepository.saveAndFlush(identity);
//            log.debug("[IdentityService] Successfully saved identity mapping for Device [{}]", deviceId);
//            return saved;
//        } catch (DataIntegrityViolationException e) {
//            log.error("[IdentityService] Failed to map Hardware ID [{}]. It is already claimed by another device.", newHardwareId);
//            throw new IllegalStateException("Hardware ID '" + newHardwareId + "' is already in use.");
//        }
//    }
    /**
     * Makes a hardware id the active mapping of a device of the caller. Another
     * tenant's device is refused as missing, also when it moved after the caller
     * was checked.
     */
    @Transactional
    public DeviceIdentity upsertMapping(UUID deviceId, String newHardwareId, String identityType, Caller caller) {
        log.info("[IdentityService] Upserting mapping for Device [{}] -> Hardware ID [{}]",
                deviceId, LogFingerprint.of(newHardwareId));

        // A device created earlier in this transaction must be in the database before it is locked.
        identityRepository.flush();
        // Locked like every other change of the device, and with its tenant as committed.
        UUID tenantId = deviceRepository.lockTenantId(deviceId)
                .orElseThrow(() -> new IllegalArgumentException("Device UUID not found: " + deviceId));
        if (!caller.ownsTenant(tenantId)) {
            log.warn("[IdentityService] Change refused, not the owner: user={} device={}", caller.userId(), deviceId);
            throw new DeviceNotFoundException();
        }
        Device device = deviceRepository.findById(deviceId)
                .orElseThrow(() -> new IllegalArgumentException("Device UUID not found: " + deviceId));
        String type = identityType != null ? identityType.toUpperCase() : "UNKNOWN";

        try {
            Claim claim = activate(device, tenantId, newHardwareId, type);
            if (!claim.granted()) {
                log.warn("[IdentityService] Hardware ID [{}] refused for Device [{}]: active on Device [{}]",
                        LogFingerprint.of(newHardwareId), deviceId, claim.heldBy());
                throw inUse(newHardwareId);
            }
            log.debug("[IdentityService] Successfully saved identity mapping for Device [{}]", deviceId);
            return claim.mapping();
        } catch (DataIntegrityViolationException e) {
            log.error("[IdentityService] Hardware ID [{}] already claimed.", LogFingerprint.of(newHardwareId));
            throw inUse(newHardwareId);
        }
    }

    private static IllegalStateException inUse(String hardwareId) {
        return new IllegalStateException("Hardware ID '" + hardwareId + "' is already in use.");
    }

    /**
     * Makes a hardware id the active mapping of a device that the caller has locked,
     * with the device's own tenant.
     *
     * @return refused, with the holding device, if another device has the id active
     */
    @Transactional
    public Claim claimMapping(Device device, String hardwareId, String identityType) {
        return activate(device, device.getTenantId(), hardwareId, identityType);
    }

    /**
     * Only an active mapping of another device keeps a hardware id. A former mapping,
     * of any device and any tenant, is removed and the id gets a new row: rows never
     * move to another device. The device keeps its {@link #KEPT_FORMER_MAPPINGS} most
     * recent former mappings.
     */
    private Claim activate(Device device, UUID tenantId, String hardwareId, String identityType) {
        UUID deviceId = device.getDeviceId();
        Optional<DeviceIdentity> existing = identityRepository.findByHardwareIdForUpdate(hardwareId);
        if (existing.isPresent()) {
            DeviceIdentity mapping = existing.get();
            UUID holder = mapping.getDevice().getDeviceId();
            if (mapping.isActive() && !holder.equals(deviceId)) {
                return new Claim(null, holder);
            }
            if (mapping.isActive()) {
                // Already this device's; its tenant follows the device.
                mapping.setTenantId(tenantId);
                return new Claim(mapping, null);
            }
            identityRepository.delete(mapping);
            identityRepository.flush();
            if (!holder.equals(deviceId)) {
                log.info("[IdentityService] Hardware ID [{}] was a former mapping of Device [{}]; now for Device [{}]",
                        LogFingerprint.of(hardwareId), holder, deviceId);
            }
        }

        List<String> changed = new ArrayList<>();
        changed.add(hardwareId);
        identityRepository.findByDevice_DeviceIdAndActiveTrue(deviceId).ifPresent(current -> {
            current.setActive(false);
            changed.add(current.getHardwareId());
        });
        identityRepository.flush();

        DeviceIdentity mapping = new DeviceIdentity();
        mapping.setDevice(device);
        mapping.setTenantId(tenantId);
        mapping.setHardwareId(hardwareId);
        mapping.setIdentityType(identityType);
        mapping.setActive(true);
        // Flushed at once: the unique constraint decides between two simultaneous claims.
        DeviceIdentity saved = identityRepository.saveAndFlush(mapping);
        identityRepository.deleteFormerMappingsBeyond(deviceId, KEPT_FORMER_MAPPINGS);
        hardwareIdCache.evictAfterCommit(changed);
        return new Claim(saved, null);
    }

    /** The device moves to another tenant; its mappings, active and former, move along. */
    @Transactional
    public void changeTenant(UUID deviceId, UUID tenantId) {
        int moved = identityRepository.changeTenant(deviceId, tenantId);
        if (moved > 0) {
            log.info("[IdentityService] {} identity mapping(s) of Device [{}] moved to tenant [{}]", moved, deviceId, tenantId);
            hardwareIdCache.evictAfterCommit(identityRepository.findHardwareIdsByDeviceId(deviceId));
        }
    }

    /**
     * -------------------------------------------------------------------
     * CLEANUP PATH (Used when a device is deleted from the system)
     * -------------------------------------------------------------------
     * Deletes EVERY mapping (active + soft-disabled history) for a device.
     * Used before device deletion: the rows hold an FK to the device.
     *
     * <p>One statement filtered by the device: a former mapping that a simultaneous
     * claim gives to another device is not this device's any more and stays.
     */
    @Transactional
    public void deleteAllMappingsForDevice(UUID deviceId) {
        List<String> hardwareIds = identityRepository.findHardwareIdsByDeviceId(deviceId);
        if (hardwareIds.isEmpty()) {
            return;
        }
        int deleted = identityRepository.deleteAllByDeviceId(deviceId);
        log.info("[IdentityService] Deleted {} identity mapping(s) for Device [{}]", deleted, deviceId);
        hardwareIdCache.evictAfterCommit(hardwareIds);
    }
}