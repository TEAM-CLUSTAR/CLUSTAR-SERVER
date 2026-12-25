package org.project.domain.review.ai.dto;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

// 답변에 대한 AI의 판정과 말. 응답 스키마가 이름순이라 판단 근거(analysis)를 먼저 쓰게 된다
// analysis는 판정을 정확하게 하려는 메모라 저장하지 않는다
public record FollowUpResult(
        @JsonPropertyDescription("먼저 쓴다. 질문이 무엇을 물었고, 마지막 답이 거기에 어떤 이유·기준으로 답했는지. 1~2문장. 질문이 묻지 않은 새 부족함은 찾지 않는다")
        String analysis,

        @JsonPropertyDescription("analysis에 맞는 다음 행동")
        FollowUpAction decision,

        @JsonPropertyDescription("사용자에게 할 말 1~2문장, 해요체. ASK_FOLLOWUP과 REDIRECT는 물음표로 끝나는 질문 1개를 담고, CLOSE_SUMMARY와 CLOSE_GENTLY는 묻지 않는다")
        String message
) {
}
