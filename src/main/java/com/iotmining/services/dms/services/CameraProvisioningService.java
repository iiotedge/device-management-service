package com.iotmining.services.dms.services;

import com.iotmining.common.data.devices.DeviceCategory;
import com.iotmining.common.data.devices.DeviceProtocol;
import com.iotmining.common.data.devices.DeviceType;
import com.iotmining.services.dms.configuration.CameraStreamingSettings;
import com.iotmining.services.dms.dto.camera.CameraRequest;
import com.iotmining.services.dms.dto.camera.CameraResolution;
import com.iotmining.services.dms.dto.camera.CameraResponse;
import com.iotmining.services.dms.dto.camera.CameraStreamingRecord;
import com.iotmining.services.dms.exceptions.CameraApiException;
import com.iotmining.services.dms.exceptions.CameraApiException.InvalidField;
import com.iotmining.services.dms.exceptions.CameraProblem;
import com.iotmining.services.dms.model.CameraStreaming;
import com.iotmining.services.dms.model.Device;
import com.iotmining.services.dms.model.DeviceIdentity;
import com.iotmining.services.dms.repository.CameraStreamingRepository;
import com.iotmining.services.dms.repository.DeviceIdentityRepository;
import com.iotmining.services.dms.repository.DeviceIdentityRepository.Holder;
import com.iotmining.services.dms.repository.DeviceRepository;
import com.iotmining.services.dms.security.Caller;
import com.iotmining.services.dms.services.DeviceIdentityService.Claim;
import com.iotmining.services.dms.security.DeviceSecurityEvaluator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Onboards cameras and keeps the data needed to stream from them. A camera is a
 * device, its hardware mapping and a streaming record, and they change together
 * or not at all. Roles are checked by the filter chain, ownership here.
 */
@Slf4j
@Service
public class CameraProvisioningService {

    private static final String IDENTITY_TYPE = "SN";
    private static final String FACILITY_ID = "facilityId";
    private static final int ATTEMPTS = 3;

    private final DeviceService deviceService;
    private final DeviceIdentityService identityService;
    private final DeviceRepository deviceRepository;
    private final DeviceIdentityRepository identityRepository;
    private final CameraStreamingRepository cameraRepository;
    private final CameraStreamingSettings settings;
    private final CameraMetrics metrics;
    private final TransactionTemplate transaction;

    public CameraProvisioningService(DeviceService deviceService,
                                     DeviceIdentityService identityService,
                                     DeviceRepository deviceRepository,
                                     DeviceIdentityRepository identityRepository,
                                     CameraStreamingRepository cameraRepository,
                                     CameraStreamingSettings settings,
                                     CameraMetrics metrics,
                                     PlatformTransactionManager transactionManager) {
        this.deviceService = deviceService;
        this.identityService = identityService;
        this.deviceRepository = deviceRepository;
        this.identityRepository = identityRepository;
        this.cameraRepository = cameraRepository;
        this.settings = settings;
        this.metrics = metrics;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /** @param newDevice false if the camera already had a device of this tenant, which was then updated */
    public record Outcome(CameraResponse camera, boolean newDevice) {
    }

    /** What one attempt did. {@code newRecord}: the device had no streaming record before. */
    private record Change(CameraStreaming camera, CameraResponse response, boolean newDevice, boolean newRecord) {
    }

    // =====================================================================
    // Changes by users
    // =====================================================================

    /** Creates the camera for the caller's tenant, or updates it if that tenant already has it. */
    public Outcome onboard(Caller caller, CameraRequest request) {
        if (caller.tenantId() == null) {
            throw new CameraApiException(CameraProblem.FORBIDDEN);
        }
        return apply(caller, request, () -> onboardOnce(caller, request));
    }

    /** Gives an existing device a streaming record, or changes it. */
    public CameraResponse attach(Caller caller, UUID deviceId, CameraRequest request) {
        return apply(caller, request, () -> {
            Device device = deviceRepository.findByIdForUpdate(deviceId)
                    .filter(caller::owns)
                    .orElseThrow(CameraProvisioningService::notFound);
            // A new record needs a token, and that is checked before the ids are.
            if (request.getCommandToken() == null && !cameraRepository.existsById(deviceId)) {
                throw tokenRequired();
            }
            Claim claim = identityService.claimMapping(device, request.getFirmwareId(), IDENTITY_TYPE);
            if (!claim.granted()) {
                throw CameraApiException.alreadyClaimed(claim.heldBy());
            }
            return store(device, false, request);
        }).camera();
    }

    @Transactional
    public void remove(Caller caller, UUID deviceId) {
        // Locked like the other changes of the camera, and checked as the device is now.
        Device device = deviceRepository.findByIdForUpdate(deviceId)
                .filter(caller::owns)
                .orElseThrow(CameraProvisioningService::notFound);
        if (cameraRepository.deleteByDeviceId(deviceId) > 0) {
            log.info("[Camera] removed: user={} tenant={} device={}", caller.userId(), device.getTenantId(), deviceId);
        }
    }

    private Change onboardOnce(Caller caller, CameraRequest request) {
        UUID tenantId = caller.tenantId();
        Optional<Holder> holder = identityRepository.findActiveHolder(request.getFirmwareId());
        if (holder.isPresent() && !tenantId.equals(holder.get().getTenantId())) {
            throw CameraApiException.alreadyClaimed(holder.get().getDeviceId());
        }
        Optional<Device> existing = holder.flatMap(active -> deviceRepository.findByIdForUpdate(active.getDeviceId()));
        // The tenant of the device decides, as it is now that the device is locked.
        if (existing.isPresent() && !caller.owns(existing.get())) {
            throw CameraApiException.alreadyClaimed(existing.get().getDeviceId());
        }

        Device device = existing.orElseGet(() -> newCamera(caller, request));
        if (existing.isPresent() && request.getName() != null) {
            device.setDeviceName(request.getName());
        }
        if (request.getFacilityId() != null) {
            Map<String, Object> attributes = new LinkedHashMap<>();
            if (device.getAttributes() != null) {
                attributes.putAll(device.getAttributes());
            }
            attributes.put(FACILITY_ID, request.getFacilityId());
            device.setAttributes(attributes);
        }
        if (!identityService.claimMapping(device, request.getFirmwareId(), IDENTITY_TYPE).granted()) {
            // It was free or ours a moment ago, so a simultaneous request took it. Look again.
            throw new ConcurrencyFailureException("The hardware mapping changed during the request");
        }
        return store(device, existing.isEmpty(), request);
    }

    private Device newCamera(Caller caller, CameraRequest request) {
        Device device = new Device();
        device.setTenantId(caller.tenantId());
        device.setDeviceName(request.getName() != null ? request.getName() : request.getFirmwareId());
        device.setCategory(DeviceCategory.CAMERA);
        device.setDeviceType(DeviceType.GENERIC_CAMERA);
        device.setProtocol(DeviceProtocol.MQTT);
        return deviceService.saveDevice(device, caller);
    }

    /** The device is new or locked, and the hardware id is its own. */
    private Change store(Device device, boolean newDevice, CameraRequest request) {
        UUID deviceId = device.getDeviceId();
        Optional<UUID> pairHolder = cameraRepository.findDeviceIdByPair(request.getGroupId(), request.getNodeId())
                .filter(holder -> !holder.equals(deviceId));
        if (pairHolder.isPresent()) {
            throw CameraApiException.alreadyClaimed(pairHolder.get());
        }

        Instant now = Instant.now();
        Optional<CameraStreaming> existing = cameraRepository.findById(deviceId);
        CameraStreaming camera = existing.orElseGet(() -> {
            CameraStreaming created = new CameraStreaming();
            created.setDevice(device);
            created.setCreatedAt(now);
            return created;
        });
        // Always the device's own tenant.
        camera.setTenantId(device.getTenantId());
        if (request.getCommandToken() != null) {
            camera.setCommandTokenEnc(settings.cipher().encrypt(deviceId, request.getCommandToken()));
        } else if (existing.isEmpty()) {
            throw tokenRequired();
        }
        camera.setGroupId(request.getGroupId());
        camera.setNodeId(request.getNodeId());
        camera.setSubStream(request.getSubStream());
        camera.setLanWhep(request.getLanWhep());
        camera.setUpdatedAt(now);

        // Flushed at once: the unique constraint decides between two simultaneous claims.
        CameraStreaming saved = cameraRepository.saveAndFlush(camera);
        return new Change(saved, response(saved, device, request.getFirmwareId()), newDevice, existing.isEmpty());
    }

    /**
     * Runs the change in a transaction. If a simultaneous request got in between,
     * the next attempt sees its result and either updates the camera or refuses.
     */
    private Outcome apply(Caller caller, CameraRequest request, Supplier<Change> change) {
        for (int attempt = 1; ; attempt++) {
            try {
                Change done = Objects.requireNonNull(transaction.execute(status -> change.get()));
                if (done.newRecord()) {
                    metrics.created();
                } else {
                    metrics.updated();
                }
                log.info("[Camera] {}: user={} tenant={} device={} group={} node={}",
                        done.newRecord() ? "created" : "updated", caller.userId(), done.camera().getTenantId(),
                        done.camera().getDeviceId(), done.camera().getGroupId(), done.camera().getNodeId());
                return new Outcome(done.response(), done.newDevice());
            } catch (DataIntegrityViolationException | ConcurrencyFailureException e) {
                if (attempt == ATTEMPTS) {
                    throw e;
                }
            } catch (CameraApiException e) {
                if (e.problem() == CameraProblem.ALREADY_CLAIMED) {
                    metrics.conflict();
                    log.warn("[Camera] refused, already claimed: user={} tenant={} group={} node={} heldBy={}",
                            caller.userId(), caller.tenantId(), request.getGroupId(), request.getNodeId(),
                            e.heldBy().map(UUID::toString).orElse("unknown"));
                } else if (e.problem() == CameraProblem.VALIDATION_FAILED) {
                    metrics.invalid();
                }
                throw e;
            }
        }
    }

    // =====================================================================
    // Reads
    // =====================================================================

    @Transactional(readOnly = true)
    public CameraResponse read(Caller caller, UUID deviceId) {
        Device device = ownDevice(caller, deviceId);
        CameraStreaming camera = cameraRepository.findById(deviceId).orElseThrow(CameraProvisioningService::notFound);
        return response(camera, device, firmwareId(deviceId));
    }

    /** For services: everything needed to start the camera, with the command token encrypted. The tenant is the device's. */
    @Transactional(readOnly = true)
    public Optional<CameraStreamingRecord> findRecord(UUID deviceId) {
        return cameraRepository.findById(deviceId).map(camera -> new CameraStreamingRecord(
                deviceId, camera.getDevice().getTenantId(), camera.getGroupId(), camera.getNodeId(), firmwareId(deviceId),
                camera.getCommandTokenEnc(), camera.getSubStream(), camera.getLanWhep(),
                camera.getUpdatedAt().toEpochMilli()));
    }

    /** For services: the device behind the camera's own ids, if all three belong to the same one. */
    @Transactional(readOnly = true)
    public Optional<CameraResolution> resolve(String groupId, String nodeId, String firmwareId) {
        return cameraRepository.findByAllIds(groupId, nodeId, firmwareId).map(camera -> {
            Device device = camera.getDevice();
            return new CameraResolution(device.getDeviceId(), device.getTenantId(), device.getDeviceName(),
                    DeviceSecurityEvaluator.readerIds(device));
        });
    }

    private Device ownDevice(Caller caller, UUID deviceId) {
        return deviceRepository.findById(deviceId)
                .filter(caller::owns)
                .orElseThrow(CameraProvisioningService::notFound);
    }

    private String firmwareId(UUID deviceId) {
        return identityRepository.findByDevice_DeviceIdAndActiveTrue(deviceId)
                .map(DeviceIdentity::getHardwareId)
                .orElse(null);
    }

    private static CameraResponse response(CameraStreaming camera, Device device, String firmwareId) {
        Object facilityId = device.getAttributes() == null ? null : device.getAttributes().get(FACILITY_ID);
        return new CameraResponse(device.getDeviceId(), firmwareId, camera.getGroupId(), camera.getNodeId(),
                device.getDeviceName(), facilityId == null ? null : facilityId.toString(),
                camera.getCommandTokenEnc() != null, camera.getSubStream(), camera.getLanWhep());
    }

    private static CameraApiException notFound() {
        return new CameraApiException(CameraProblem.NOT_FOUND);
    }

    private static CameraApiException tokenRequired() {
        return new CameraApiException(CameraProblem.VALIDATION_FAILED,
                List.of(new InvalidField(CameraRequestValidator.TOKEN_POINTER, "is required")));
    }
}
