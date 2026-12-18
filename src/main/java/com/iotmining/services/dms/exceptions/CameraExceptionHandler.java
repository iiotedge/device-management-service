package com.iotmining.services.dms.exceptions;

import com.iotmining.services.dms.controller.CameraController;
import com.iotmining.services.dms.controller.InternalCameraController;
import com.iotmining.services.dms.exceptions.CameraApiException.InvalidField;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.sql.SQLException;
import java.util.List;

/** Error answers of the camera endpoints. The other endpoints keep the format of {@link GlobalExceptionHandler}. */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = {CameraController.class, InternalCameraController.class})
public class CameraExceptionHandler {

    @ExceptionHandler(CameraApiException.class)
    public ResponseEntity<ProblemDetail> known(CameraApiException e) {
        return answer(e.problem(), e.invalidFields());
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ProblemDetail> missingParameter(MissingServletRequestParameterException e) {
        return answer(CameraProblem.MALFORMED_REQUEST, List.of(new InvalidField(e.getParameterName(), "is required")));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ProblemDetail> accessDenied(AccessDeniedException e) {
        return answer(CameraProblem.FORBIDDEN, List.of());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> unexpected(Exception e) {
        if (e instanceof DataAccessException) {
            // The database's message can quote values of the request, such as a firmware id.
            log.error("Camera request failed: {}", describe(e));
        } else {
            log.error("Camera request failed", e);
        }
        return answer(CameraProblem.INTERNAL, List.of());
    }

    /** A database error without its message: the exception, the SQL state and the constraint, if known. */
    static String describe(Throwable error) {
        String sqlState = null;
        String constraint = null;
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 10; depth++, cause = cause.getCause()) {
            if (sqlState == null && cause instanceof SQLException sql) {
                sqlState = sql.getSQLState();
            }
            if (constraint == null && cause instanceof ConstraintViolationException violation) {
                constraint = violation.getConstraintName();
            }
        }
        return error.getClass().getSimpleName() + " (sqlState=" + sqlState + ", constraint=" + constraint + ")";
    }

    private static ResponseEntity<ProblemDetail> answer(CameraProblem problem, List<InvalidField> fields) {
        ProblemDetail body = problem.toProblemDetail();
        if (!fields.isEmpty()) {
            body.setProperty("errors", fields);
        }
        return ResponseEntity.status(body.getStatus()).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body);
    }
}
