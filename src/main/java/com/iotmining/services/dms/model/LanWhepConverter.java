package com.iotmining.services.dms.model;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iotmining.services.dms.dto.camera.LanWhep;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter
public class LanWhepConverter implements AttributeConverter<LanWhep, String> {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public String convertToDatabaseColumn(LanWhep value) {
        try {
            return value == null ? null : JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Could not write lan_whep", e);
        }
    }

    @Override
    public LanWhep convertToEntityAttribute(String value) {
        try {
            return value == null ? null : JSON.readValue(value, LanWhep.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Could not read lan_whep", e);
        }
    }
}
