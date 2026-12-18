package com.iotmining.services.dms.dto.camera;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * Onboards a camera, or changes its streaming data. {@code firmwareId} is the
 * camera's own id, not the id of the device on the platform. The command token
 * can only be written: it is left out of JSON output and of {@link #toString()}.
 */
@Getter
@Setter
@ToString
public class CameraRequest {

    private String firmwareId;
    private String groupId;
    private String nodeId;

    @ToString.Exclude
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String commandToken;

    /** Only used when onboarding. */
    private String name;
    /** Only used when onboarding. */
    private String facilityId;

    private Boolean subStream;
    private LanWhep lanWhep;
}
