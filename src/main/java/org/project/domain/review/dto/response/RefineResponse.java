package org.project.domain.review.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(requiredProperties = {"findingId", "refinedText", "rawText"})
public record RefineResponse(
        @Schema(description = "빈틈 카드 ID")
        Long findingId,

        @Schema(description = "AI가 다듬은 문장(줄바꿈 \\n). 첫 줄은 짚은 문장(anchorText)을 대신할 문장, 둘째 줄부터는 그 아래에 붙을 \"항목: 내용\" 줄. 문서에 넣을 내용이 없는 답이면 빈 문자열이며, 이때는 미리보기를 열지 않고 aiMessage만 보여준다",
                example = "전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.\n선정 기준: 1~2학년이 기초 전공책을 제일 많이 사기 때문이다.\n그 외 학생: 3~4학년도 살 수 있지만, 홍보는 저학년 위주로 한다.")
        String refinedText,

        @Schema(description = "내 답 원문(보낸 순서대로 줄바꿈). '원문 비교'에 보여준다")
        String rawText,

        @Schema(description = "미리보기 안내. refinedText가 비어 있으면 넣을 내용이 없다는 안내")
        ReviewMessageResponse aiMessage
) {
}
