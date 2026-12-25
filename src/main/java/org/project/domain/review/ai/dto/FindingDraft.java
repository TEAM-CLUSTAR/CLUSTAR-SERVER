package org.project.domain.review.ai.dto;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

// AI가 돌려준 빈틈 하나(검증 전).
// 필드 설명은 응답 스키마에 실려 Gemini가 각 칸을 쓸 때 규칙을 바로 옆에서 보게 한다
public record FindingDraft(
        @JsonPropertyDescription("빈틈에 맞게 직접 정한 한글 유형명. 한글과 공백만 20자 이내")
        String category,

        @JsonPropertyDescription("anchorText가 속한 소제목을 본문 표기 그대로. 없으면 빈 문자열")
        String sectionLabel,

        @JsonPropertyDescription("본문 문장 하나를 한 글자도 바꾸지 않고 통째로 복사. 소제목 줄 금지. 다른 카드와 겹치지 않게")
        String anchorText,

        @JsonPropertyDescription("이 결정이 실제로 어떻게 작동하는지, 무엇이 문제인지 드러내는 한 문장. 25자 안팎, 해요체. '~기준이 없어요'로 뭉뚱그리지 않는다. 질문형 금지")
        String title,

        @JsonPropertyDescription("이 결정대로 하면 놓치는 사람이나 상황을 구체적으로 하나. 1~2문장. 해요체(~어요/~예요)로 쓰고 '~습니다'는 쓰지 않는다")
        String reason,

        @JsonPropertyDescription("왜 빈틈으로 봤는지. 글의 목적이나 다른 문장과 이어서 어떤 전제가 깔려 있는지 1~2문장. reason을 되풀이하지 않는다. 해요체, '~습니다' 금지")
        String evidence,

        @JsonPropertyDescription("본문 표현을 작은따옴표로 인용하고, 놓친 상황 하나를 붙여 글쓴이의 이유나 생각을 묻는 열린 질문 1개. 1~2문장, 해요체, 물음표로 끝. 해결책, 선택지, 자료 조사 요구 금지")
        String question
) {
}
