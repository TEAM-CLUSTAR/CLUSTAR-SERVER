package org.project.domain.review.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

public record FollowUpResponse(
        @Schema(description = "빈틈 카드 ID") Long findingId,
        @Schema(description = "다시 생성한 후속 질문 또는 마무리 말") ReviewMessageResponse aiMessage
) {
}
