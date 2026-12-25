package org.project.domain.review.ai.dto;

import org.project.domain.review.entity.ReviewMessageRole;

// 카드 안의 대화 한 줄(AI 질문 또는 사용자 답)
public record DialogueLine(ReviewMessageRole role, String content) {
}
