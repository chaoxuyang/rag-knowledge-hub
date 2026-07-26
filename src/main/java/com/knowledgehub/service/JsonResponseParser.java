package com.knowledgehub.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

@Component
public class JsonResponseParser {

    private final ObjectMapper objectMapper;

    public JsonResponseParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public JsonNode parse(String raw) {
        try {
            String value = raw == null ? "" : raw.trim();
            if (value.startsWith("```")) {
                value = value.replaceFirst("^```(?:json)?\\s*", "")
                        .replaceFirst("\\s*```$", "");
            }
            int objectStart = value.indexOf('{');
            int objectEnd = value.lastIndexOf('}');
            if (objectStart >= 0 && objectEnd > objectStart) {
                value = value.substring(objectStart, objectEnd + 1);
            }
            return objectMapper.readTree(value);
        } catch (Exception e) {
            throw new IllegalArgumentException("无法解析模型 JSON 输出", e);
        }
    }
}
