package org.project.domain.review.ai.dto;

import java.util.List;

// 답변을 판정할 때 AI에게 넘기는 재료(본문, 카드, 첫 질문부터 마지막 답까지의 대화)
// answerId: 판정할 마지막 답. 그사이 새 답이 오면 이 판정은 저장하지 않는다
// canAsk: 질문을 더 해도 되는지. false면 끝내는 말만 한다
public record FollowUpInput(
        Long memoId,
        Long answerId,
        String memoTitle,
        String memoContent,
        String sectionLabel,
        String anchorText,
        String reason,
        String evidence,
        List<DialogueLine> dialogue,
        boolean canAsk
) {
}
