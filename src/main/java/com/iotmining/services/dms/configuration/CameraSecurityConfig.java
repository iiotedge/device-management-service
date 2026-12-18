package com.iotmining.services.dms.configuration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.iotmining.services.dms.exceptions.CameraProblem;
import com.iotmining.services.dms.security.LiteJwtAuthenticationFilter;
import com.iotmining.services.dms.security.ServiceTokenFilter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfigurationSource;

/** Filter chains of the camera endpoints. Every other path uses the chain in {@link SecurityConfig}. */
@Configuration
@RequiredArgsConstructor
public class CameraSecurityConfig {

    private final ObjectMapper json;

    /** Service-to-service reads. User tokens and the X-Internal-API-Key header do not work here. */
    @Bean
    @Order(1)
    public SecurityFilterChain internalFilterChain(HttpSecurity http, CameraStreamingSettings settings) throws Exception {
        return http
                .securityMatcher("/internal/**")
                .csrf(AbstractHttpConfigurer::disable)
                .cors(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().hasRole(ServiceTokenFilter.ROLE))
                .addFilterBefore(new ServiceTokenFilter(settings, json), UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    /** Onboarding and streaming data, for admins and managers. Ownership is checked in the service. */
    @Bean
    @Order(2)
    public SecurityFilterChain cameraFilterChain(HttpSecurity http,
            LiteJwtAuthenticationFilter jwtFilter,
            ObjectProvider<CorsConfigurationSource> corsConfigurationSource) throws Exception {
        SecurityConfig.configureCors(http, corsConfigurationSource);
        return http
                .securityMatcher("/api/v1/devices/cameras", "/api/v1/devices/*/streaming")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .anyRequest().hasAnyRole("ADMIN", "MANAGER", "SUPER_ADMIN"))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, e) ->
                                CameraProblem.UNAUTHENTICATED.write(request, response, json))
                        .accessDeniedHandler((request, response, e) ->
                                CameraProblem.FORBIDDEN.write(request, response, json)))
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }
}
