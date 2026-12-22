package org.project.domain.review.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import org.project.domain.review.entity.FindingStatus;

@Schema(requiredProperties = {"findingId", "status", "answer"})
public record AnswerResponse(
        @Schema(description = "빈틈 카드 ID")
        Long findingId,

        @Schema(description = "카드 상태. 답을 보내면 ANSWERING")
        FindingStatus status,

        @Schema(description = "방금 저장된 내 답")
        ReviewMessageResponse answer,

        @Schema(description = "첫 답은 후속 질문, 이후 답은 안내. 첫 답에서 null이면 후속 질문 재시도 가능",
                nullable = true)
        ReviewMessageResponse aiMessage
) {
}
