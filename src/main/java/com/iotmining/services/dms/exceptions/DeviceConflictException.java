package com.iotmining.services.dms.exceptions;

/** The change contradicts the current state of the device. Answered with 409 and the message. */
public class DeviceConflictException extends RuntimeException {

    public DeviceConflictException(String message) {
        super(message);
    }
}
