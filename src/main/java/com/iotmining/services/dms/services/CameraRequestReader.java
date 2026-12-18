package com.iotmining.services.dms.services;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iotmining.services.dms.dto.camera.CameraRequest;
import com.iotmining.services.dms.exceptions.CameraApiException;
import com.iotmining.services.dms.exceptions.CameraApiException.InvalidField;
import com.iotmining.services.dms.exceptions.CameraProblem;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * Reads and validates the body of a camera request. Done here and not by
 * {@code @RequestBody}, because the exceptions of the JSON parser and of bean
 * validation quote the submitted text, which can be the command token.
 */
@Component
@RequiredArgsConstructor
public class CameraRequestReader {

    /** Far above any valid request. */
    private static final int MAX_BYTES = 16 * 1024;

    private final ObjectMapper json;
    private final CameraMetrics metrics;

    public CameraRequest read(InputStream body, boolean tokenRequired) throws IOException {
        byte[] content = body.readNBytes(MAX_BYTES + 1);
        CameraRequest request = content.length > MAX_BYTES ? null : parse(content);
        if (request == null) {
            throw refuse(CameraProblem.MALFORMED_REQUEST, List.of());
        }
        request.setName(emptyToNull(request.getName()));
        request.setFacilityId(emptyToNull(request.getFacilityId()));

        List<InvalidField> invalid = CameraRequestValidator.validate(request, tokenRequired);
        if (!invalid.isEmpty()) {
            throw refuse(CameraProblem.VALIDATION_FAILED, invalid);
        }
        return request;
    }

    private CameraRequest parse(byte[] content) throws IOException {
        try {
            return json.readValue(content, CameraRequest.class);
        } catch (JsonProcessingException e) {
            // Without the cause: its message quotes the text it could not read.
            String pointer = e instanceof JsonMappingException mapping ? pointer(mapping) : "";
            throw refuse(CameraProblem.MALFORMED_REQUEST, pointer.isEmpty()
                    ? List.of()
                    : List.of(new InvalidField(pointer, "has the wrong type or is not valid JSON")));
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** Only names of our own fields: unknown ones are skipped and never part of the path. */
    private static String pointer(JsonMappingException e) {
        JsonPointer pointer = JsonPointer.empty();
        for (JsonMappingException.Reference step : e.getPath()) {
            if (step.getFieldName() != null) {
                pointer = pointer.appendProperty(step.getFieldName());
            }
        }
        return pointer.toString();
    }

    private CameraApiException refuse(CameraProblem problem, List<InvalidField> fields) {
        metrics.invalid();
        return new CameraApiException(problem, fields);
    }
}
