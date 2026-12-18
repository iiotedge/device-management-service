package com.iotmining.services.dms.security;

import com.iotmining.services.dms.model.Device;
import io.jsonwebtoken.Claims;
import org.springframework.security.core.Authentication;

import java.util.UUID;

/**
 * The signed-in user as described by the verified token. Tenant and user are
 * null when the token does not carry them, and for service principals.
 */
public record Caller(UUID tenantId, UUID userId, boolean superAdmin) {

    public static Caller of(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof Claims claims) {
            return new Caller(
                    toUuid(claims.get("tenantId", String.class)),
                    toUuid(claims.get("userId", String.class)),
                    Boolean.TRUE.equals(claims.get("superAdmin", Boolean.class)));
        }
        return new Caller(null, null, false);
    }

    /** True for the owning tenant and for a super admin; sharing a device or making it public does not count. */
    public boolean owns(Device device) {
        return ownsTenant(device.getTenantId());
    }

    /** The same rule for a device of the given tenant. */
    public boolean ownsTenant(UUID deviceTenantId) {
        return superAdmin || (tenantId != null && tenantId.equals(deviceTenantId));
    }

    /** Null for anything that is not a UUID. */
    static UUID toUuid(String value) {
        try {
            return value == null ? null : UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
