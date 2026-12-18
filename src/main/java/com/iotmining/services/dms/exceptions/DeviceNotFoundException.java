package com.iotmining.services.dms.exceptions;

/** The device does not exist, or the caller may not know that it does. Both look the same to the caller. */
public class DeviceNotFoundException extends RuntimeException {

    public DeviceNotFoundException() {
        super("Device not found");
    }
}
