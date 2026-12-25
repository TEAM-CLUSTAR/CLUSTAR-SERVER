package org.project.domain.review.ai.dto;

// 사용자 답을 읽고 AI가 고르는 다음 행동
public enum FollowUpAction {
    // 검토하지 않은 전제가 남아 하나 더 묻는다
    ASK_FOLLOWUP,
    // 이유나 기준을 충분히 설명했으므로 요약하고 끝낸다
    CLOSE_SUMMARY,
    // 모르겠다거나 지친 기색이면 미정으로 두고 끝낸다
    CLOSE_GENTLY,
    // 대신 정해 달라거나 딴 이야기면 원래 질문으로 돌아온다
    REDIRECT;

    public boolean isClosing() {
        return this == CLOSE_SUMMARY || this == CLOSE_GENTLY;
    }
}
