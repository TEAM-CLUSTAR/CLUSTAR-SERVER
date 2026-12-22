package org.project.domain.review.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

final class AnalysisSchema {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AnalysisSchema() {
    }

    static String forGemini(String jsonSchema) {
        try {
            ObjectNode root = (ObjectNode) MAPPER.readTree(jsonSchema);
            // Gemini 스키마는 메타 정보 키를 받지 않는다
            root.remove("$schema");

            return MAPPER.writeValueAsString(root);
        } catch (JsonProcessingException | ClassCastException e) {
            throw new IllegalStateException("분석 응답 스키마를 만들 수 없음", e);
        }
    }
}
