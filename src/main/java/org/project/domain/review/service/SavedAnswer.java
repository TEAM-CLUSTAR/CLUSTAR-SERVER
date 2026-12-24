package org.project.domain.review.service;

import org.project.domain.review.ai.dto.FollowUpInput;
import org.project.domain.review.dto.response.ReviewMessageResponse;
import org.project.domain.review.entity.FindingStatus;

// 답을 저장한 결과. 대화가 이미 마무리됐으면 followUpInput이 null이다(AI를 부르지 않는다)
public record SavedAnswer(
        ReviewMessageResponse answer,
        FindingStatus status,
        FollowUpInput followUpInput
) {
}
