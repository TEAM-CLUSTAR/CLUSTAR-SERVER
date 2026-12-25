package org.project.domain.review.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import org.project.domain.memo.entity.Memo;
import org.project.domain.review.entity.FindingStatus;
import org.project.domain.review.entity.ReviewFinding;

import java.time.LocalDateTime;

@Schema(requiredProperties = {"memoId", "content", "updatedAt", "finding"})
public record ApplyResponse(
        @Schema(description = "메모 ID")
        Long memoId,

        @Schema(description = "반영 또는 되돌리기 후 본문 전체. 프론트는 편집기 내용을 반드시 이 값으로 바꿔야 한다(자동 저장이 덮어쓰지 않도록)")
        String content,

        @Schema(description = "메모 수정 시각")
        LocalDateTime updatedAt,

        @Schema(description = "변경된 카드")
        AppliedFinding finding,

        @Schema(description = "반영 완료 안내. 되돌리기 시 null", nullable = true)
        ReviewMessageResponse aiMessage
) {
    public static ApplyResponse of(Memo memo, ReviewFinding finding) {
        return new ApplyResponse(
                memo.getId(),
                memo.getContent(),
                memo.getUpdatedAt(),
                new AppliedFinding(finding.getId(), finding.getStatus(), finding.getAppliedText()),
                finding.isApplied() ? ReviewMessageResponse.guide(
                        "본문에 넣었어요. ✓ 표시가 붙은 문장이에요. 그대로 두거나 직접 고치면 돼요.") : null
        );
    }

    public record AppliedFinding(
            @Schema(description = "빈틈 카드 ID")
            Long findingId,

            @Schema(description = "반영 시 APPLIED, 되돌리면 ANSWERING")
            FindingStatus status,

            @Schema(description = "본문에 넣은 문장. 검토 중 반영 블록 표시에 쓴다. 다듬은 문장이면 첫 줄이 anchorText를 대신했으므로 본문에서 anchorText 대신 이 문장을 찾는다")
            String appliedText
    ) {
    }
}
