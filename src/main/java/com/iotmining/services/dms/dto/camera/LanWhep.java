package com.iotmining.services.dms.dto.camera;

import com.fasterxml.jackson.annotation.JsonInclude;

/** Where the camera serves WebRTC in its own network, as given when it was onboarded. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LanWhep(String host, Integer port, Paths paths) {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Paths(String main, String sub) {
    }
}
