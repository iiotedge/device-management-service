package com.iotmining.services.dms.exceptions;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;

/** The errors of the camera endpoints, as RFC 9457 problem details. Clients switch on {@code code}. */
public enum CameraProblem {

    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "The request is not readable"),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "Authentication is required"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "Not allowed"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Not found"),
    ALREADY_CLAIMED(HttpStatus.CONFLICT, "The camera is already in use"),
    VALIDATION_FAILED(HttpStatus.UNPROCESSABLE_ENTITY, "Request validation failed"),
    INTERNAL(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error"),
    STREAMING_NOT_CONFIGURED(HttpStatus.SERVICE_UNAVAILABLE, "Camera streaming is not configured");

    private final HttpStatus status;
    private final String title;

    CameraProblem(HttpStatus status, String title) {
        this.status = status;
        this.title = title;
    }

    public ProblemDetail toProblemDetail() {
        ProblemDetail problem = ProblemDetail.forStatus(status);
        problem.setType(URI.create("https://iiotedge.in/problems/"
                + name().toLowerCase(Locale.ROOT).replace('_', '-')));
        problem.setTitle(title);
        problem.setProperty("code", name());
        return problem;
    }

    /** For security filters, which answer before a controller is reached. */
    public void write(HttpServletRequest request, HttpServletResponse response, ObjectMapper json) throws IOException {
        ProblemDetail problem = toProblemDetail();
        problem.setInstance(URI.create(request.getRequestURI()));
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(response.getOutputStream(), problem);
    }
}
