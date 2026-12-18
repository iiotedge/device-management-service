package com.iotmining.services.dms.repository;

import com.iotmining.services.dms.model.DeviceIdentity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DeviceIdentityRepository extends JpaRepository<DeviceIdentity, UUID> {

    @Query("SELECT di.device.deviceId FROM DeviceIdentity di WHERE di.hardwareId = :hardwareId AND di.active = true")
    Optional<UUID> findDeviceIdByHardwareId(@Param("hardwareId") String hardwareId);

    Optional<DeviceIdentity> findByDevice_DeviceIdAndActiveTrue(UUID deviceId);

    List<DeviceIdentity> findAllByDevice_DeviceIdOrderByCreatedAtDesc(UUID deviceId);

    /** Who has a hardware id, without loading the mapping or its device. */
    interface Holder {
        UUID getDeviceId();

        UUID getTenantId();
    }

    /** The device whose active mapping has the hardware id. Former mappings do not count. */
    @Query("SELECT di.device.deviceId AS deviceId, di.tenantId AS tenantId " +
            "FROM DeviceIdentity di WHERE di.hardwareId = :hardwareId AND di.active = true")
    Optional<Holder> findActiveHolder(@Param("hardwareId") String hardwareId);

    /** Active or not: a hardware id has at most one row. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT di FROM DeviceIdentity di WHERE di.hardwareId = :hardwareId")
    Optional<DeviceIdentity> findByHardwareIdForUpdate(@Param("hardwareId") String hardwareId);

    @Query("SELECT di.hardwareId FROM DeviceIdentity di WHERE di.device.deviceId = :deviceId")
    List<String> findHardwareIdsByDeviceId(@Param("deviceId") UUID deviceId);

    /** One statement: it removes the rows that belong to the device when it runs, and no other row. */
    @Modifying
    @Query("DELETE FROM DeviceIdentity di WHERE di.device.deviceId = :deviceId")
    int deleteAllByDeviceId(@Param("deviceId") UUID deviceId);

    /** The mappings follow their device into another tenant. */
    @Modifying
    @Query("UPDATE DeviceIdentity di SET di.tenantId = :tenantId WHERE di.device.deviceId = :deviceId")
    int changeTenant(@Param("deviceId") UUID deviceId, @Param("tenantId") UUID tenantId);

    /** Keeps the {@code keep} most recent former mappings of the device and removes the older ones. */
    @Modifying
    @Query(value = "DELETE FROM device_identity WHERE id IN (SELECT id FROM device_identity "
            + "WHERE device_id = :deviceId AND is_active = false "
            + "ORDER BY created_at DESC, id DESC OFFSET :keep)", nativeQuery = true)
    int deleteFormerMappingsBeyond(@Param("deviceId") UUID deviceId, @Param("keep") int keep);
}
