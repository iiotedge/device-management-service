package com.iotmining.services.dms.repository;

import com.iotmining.services.dms.model.CameraStreaming;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface CameraStreamingRepository extends JpaRepository<CameraStreaming, UUID> {

    /** The device that has the pair of group and node. */
    @Query("SELECT c.deviceId FROM CameraStreaming c WHERE c.groupId = :groupId AND c.nodeId = :nodeId")
    Optional<UUID> findDeviceIdByPair(@Param("groupId") String groupId, @Param("nodeId") String nodeId);

    /** Finds the camera only if the pair and the active hardware id belong to the same device. */
    @Query("SELECT c FROM CameraStreaming c JOIN FETCH c.device d " +
            "WHERE c.groupId = :groupId AND c.nodeId = :nodeId AND EXISTS (" +
            "SELECT 1 FROM DeviceIdentity i WHERE i.device = d AND i.hardwareId = :hardwareId AND i.active = true)")
    Optional<CameraStreaming> findByAllIds(@Param("groupId") String groupId,
                                           @Param("nodeId") String nodeId,
                                           @Param("hardwareId") String hardwareId);

    @Modifying
    @Query("DELETE FROM CameraStreaming c WHERE c.deviceId = :deviceId")
    int deleteByDeviceId(@Param("deviceId") UUID deviceId);
}
