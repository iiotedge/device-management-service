package com.iotmining.services.dms.model;

import com.iotmining.services.dms.dto.camera.LanWhep;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapsId;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

import java.time.Instant;
import java.util.UUID;

/**
 * How a camera is addressed for streaming, at most one row per device. Group and
 * node address one camera in the whole system, so a pair can be used only once.
 * The row goes with its device.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "camera_streaming",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_camera_streaming_group_node", columnNames = {"group_id", "node_id"}),
        indexes = @Index(name = "idx_camera_streaming_tenant", columnList = "tenant_id"))
public class CameraStreaming {

    @Id
    @Column(name = "device_id")
    private UUID deviceId;

    @MapsId
    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "device_id", foreignKey = @ForeignKey(name = "fk_camera_streaming_device"))
    @OnDelete(action = OnDeleteAction.CASCADE)
    private Device device;

    @Column(name = "tenant_id", nullable = false)
    private UUID tenantId;

    @Column(name = "group_id", nullable = false, length = 64)
    private String groupId;

    @Column(name = "node_id", nullable = false, length = 64)
    private String nodeId;

    @Column(name = "command_token_enc", nullable = false, length = 512)
    private String commandTokenEnc;

    @Column(name = "sub_stream")
    private Boolean subStream;

    @Convert(converter = LanWhepConverter.class)
    @Column(name = "lan_whep", columnDefinition = "TEXT")
    private LanWhep lanWhep;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
}
