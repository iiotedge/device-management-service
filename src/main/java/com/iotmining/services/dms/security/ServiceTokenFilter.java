package com.iotmining.services.dms.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.iotmining.services.dms.configuration.CameraStreamingSettings;
import com.iotmining.services.dms.exceptions.CameraProblem;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * Lets a service in with the header {@code X-Service-Token}. Not a Spring
 * component on purpose: Boot would register it for every request, but it belongs
 * only to the filter chain of {@code /internal/**}.
 */
public class ServiceTokenFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Service-Token";
    public static final String ROLE = "CAMERA_SERVICE";

    private final CameraStreamingSettings settings;
    private final ObjectMapper json;

    public ServiceTokenFilter(CameraStreamingSettings settings, ObjectMapper json) {
        this.settings = settings;
        this.json = json;
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain chain) throws ServletException, IOException {
        if (!settings.isConfigured()) {
            CameraProblem.STREAMING_NOT_CONFIGURED.write(request, response, json);
            return;
        }
        if (!settings.isServiceToken(request.getHeader(HEADER))) {
            CameraProblem.UNAUTHENTICATED.write(request, response, json);
            return;
        }
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "camera-service", null, List.of(new SimpleGrantedAuthority("ROLE_" + ROLE))));
        chain.doFilter(request, response);
    }
}
