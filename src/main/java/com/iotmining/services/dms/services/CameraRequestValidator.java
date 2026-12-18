package com.iotmining.services.dms.services;

import com.iotmining.services.dms.dto.camera.CameraRequest;
import com.iotmining.services.dms.dto.camera.LanWhep;
import com.iotmining.services.dms.exceptions.CameraApiException.InvalidField;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Field rules of a camera request. The result names fields and rules only, never
 * a submitted value, so it can be returned and logged.
 */
final class CameraRequestValidator {

    static final String TOKEN_POINTER = "/commandToken";

    /** Group and node become MQTT topic levels: no separators and no wildcards. */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern TOKEN = Pattern.compile("[\\x21-\\x7E]{8,256}");
    /** Together with {@link #isSegmented}: segments separated by single slashes, no dots. */
    private static final Pattern PATH = Pattern.compile("[A-Za-z0-9_/-]{1,64}");

    private static final Pattern LOCAL_NAME =
            Pattern.compile("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.){1,8}local", Pattern.CASE_INSENSITIVE);
    /** A name that starts with "localhost" can mean the phone itself, not a camera. */
    private static final Pattern LOOPBACK_NAME = Pattern.compile("localhost\\..*", Pattern.CASE_INSENSITIVE);
    private static final String OCTET = "(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    private static final Pattern PRIVATE_IPV4 = Pattern.compile(
            "(?:10\\." + OCTET + "|172\\.(?:1[6-9]|2\\d|3[01])|192\\.168)\\." + OCTET + "\\." + OCTET);
    private static final Pattern IPV6_CHARACTERS = Pattern.compile("[0-9A-Fa-f:]{2,39}");

    private static final int MAX_NAME = 100;
    private static final int MAX_FACILITY_ID = 64;

    private final List<InvalidField> invalid = new ArrayList<>();

    private CameraRequestValidator() {
    }

    static List<InvalidField> validate(CameraRequest request, boolean tokenRequired) {
        CameraRequestValidator validator = new CameraRequestValidator();
        validator.check(request, tokenRequired);
        return validator.invalid;
    }

    private void check(CameraRequest request, boolean tokenRequired) {
        requireId("/firmwareId", request.getFirmwareId());
        requireId("/groupId", request.getGroupId());
        requireId("/nodeId", request.getNodeId());

        if (request.getCommandToken() == null) {
            if (tokenRequired) {
                reject(TOKEN_POINTER, "is required");
            }
        } else if (!TOKEN.matcher(request.getCommandToken()).matches()) {
            reject(TOKEN_POINTER, "must be 8 to 256 printable ASCII characters without spaces");
        }

        checkText("/name", request.getName(), MAX_NAME);
        checkText("/facilityId", request.getFacilityId(), MAX_FACILITY_ID);
        if (request.getLanWhep() != null) {
            check(request.getLanWhep());
        }
    }

    private void check(LanWhep lanWhep) {
        if (lanWhep.host() == null) {
            reject("/lanWhep/host", "is required");
        } else if (!isLanHost(lanWhep.host())) {
            reject("/lanWhep/host", "must be a private address or a .local name");
        }
        if (lanWhep.port() == null) {
            reject("/lanWhep/port", "is required");
        } else if (lanWhep.port() < 1 || lanWhep.port() > 65535) {
            reject("/lanWhep/port", "must be from 1 to 65535");
        }
        if (lanWhep.paths() != null) {
            checkPath("/lanWhep/paths/main", lanWhep.paths().main());
            checkPath("/lanWhep/paths/sub", lanWhep.paths().sub());
        }
    }

    private void requireId(String pointer, String value) {
        if (value == null) {
            reject(pointer, "is required");
        } else if (!ID.matcher(value).matches()) {
            reject(pointer, "must be 1 to 64 letters, digits, '_' or '-'");
        }
    }

    private void checkText(String pointer, String value, int maxLength) {
        if (value != null && (value.length() > maxLength || value.chars().anyMatch(Character::isISOControl))) {
            reject(pointer, "must be at most " + maxLength + " characters, without control characters");
        }
    }

    private void checkPath(String pointer, String value) {
        if (value != null && (!PATH.matcher(value).matches() || !isSegmented(value))) {
            reject(pointer, "must be 1 to 64 characters: segments of letters, digits, '_' or '-', "
                    + "separated by single '/'");
        }
    }

    /** No leading, trailing or empty segment. */
    private static boolean isSegmented(String path) {
        return !path.startsWith("/") && !path.endsWith("/") && !path.contains("//");
    }

    private void reject(String pointer, String detail) {
        invalid.add(new InvalidField(pointer, detail));
    }

    /** Never resolves a name: only the text decides. */
    private static boolean isLanHost(String host) {
        return (LOCAL_NAME.matcher(host).matches() && !LOOPBACK_NAME.matcher(host).matches())
                || PRIVATE_IPV4.matcher(host).matches()
                || isUniqueLocalIpv6(host);
    }

    private static boolean isUniqueLocalIpv6(String host) {
        if (host.indexOf(':') < 0 || !IPV6_CHARACTERS.matcher(host).matches()) {
            return false;
        }
        try {
            // With a colon in it this is parsed as an address, not looked up.
            InetAddress address = InetAddress.getByName(host);
            return address instanceof Inet6Address && (address.getAddress()[0] & 0xFE) == 0xFC;
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
