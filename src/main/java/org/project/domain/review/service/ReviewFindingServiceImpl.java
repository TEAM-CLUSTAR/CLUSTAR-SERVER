package org.project.domain.review.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.project.domain.review.ai.ReviewAiClient;
import org.project.domain.review.ai.dto.FollowUpInput;
import org.project.domain.review.ai.dto.FollowUpResult;
import org.project.domain.review.ai.dto.RefineInput;
import org.project.domain.review.dto.request.ApplyType;
import org.project.domain.review.dto.response.ApplyResponse;
import org.project.domain.review.dto.response.FollowUpResponse;
import org.project.domain.review.dto.response.RefineResponse;
import org.project.global.exception.errorcode.ReviewErrorCode;
import org.project.domain.review.config.ReviewProperties;
import org.project.domain.review.dto.response.AnswerResponse;
import org.project.domain.review.dto.response.ReviewMessageResponse;
import org.project.global.exception.domainException.ReviewException;
import org.project.global.exception.domainException.ReviewLengthException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ReviewFindingServiceImpl implements ReviewFindingService {

    private static final String SUMMARY_GUIDE = "이대로 문서에 담으려면 입력창 위 [반영하기]를 눌러 주세요. 더 떠오르는 게 있으면 이어서 적어도 돼요.";
    private static final String GENTLE_GUIDE = "나중에 떠오르면 여기에 이어서 적어 주세요.";
    private static final String NOTHING_TO_APPLY_GUIDE = "아직 문서에 넣을 내용이 없어요. 이유나 기준을 한 줄 적은 뒤 다시 [반영하기]를 눌러 주세요.";

    private final ReviewWriter reviewWriter;
    private final ReviewAiClient reviewAiClient;
    private final ReviewProperties reviewProperties;

    // 답 저장(짧은 트랜잭션) → AI가 답을 읽고 더 묻거나 마무리(트랜잭션 밖) → AI 말 저장. 이미 마무리된 대화면 안내만 한다.
    // AI가 실패해도 사용자 답은 이미 저장돼 있으므로 에러 대신 aiMessage 없이 응답한다
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public AnswerResponse answer(Long userId, Long reviewId, Long findingId, String content) {
        validateAnswerLength(content);

        SavedAnswer saved = reviewWriter.saveAnswer(userId, reviewId, findingId, content);
        ReviewMessageResponse aiMessage = saved.followUpInput() == null
                ? ReviewMessageResponse.guide("더 떠오르는 게 있으면 이어서 적어 주세요. 다 적었으면 입력창 위 [반영하기]를 눌러 주세요. "
                        + "여기 적은 내용만으로 문서 문장을 다듬어 드릴게요.")
                : createFollowUp(findingId, saved);

        return new AnswerResponse(findingId, saved.status(), saved.answer(), aiMessage);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public FollowUpResponse retryFollowUp(Long userId, Long reviewId, Long findingId) {
        FollowUpInput input = reviewWriter.prepareFollowUp(userId, reviewId, findingId);
        ReviewMessageResponse message = createAiMessage(findingId, input);
        if (message == null) {
            throw new ReviewException(ReviewErrorCode.FOLLOW_UP_UNAVAILABLE);
        }
        return new FollowUpResponse(findingId, message);
    }

    @Override
    @Transactional
    public ApplyResponse undo(Long userId, Long reviewId, Long findingId) {
        return reviewWriter.undo(userId, reviewId, findingId);
    }

    // 재료 준비(읽기 트랜잭션) → AI 다듬기(트랜잭션 밖). 미리보기는 저장하지 않는다(취소는 화면만 닫으면 끝)
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public RefineResponse refine(Long userId, Long reviewId, Long findingId) {
        RefineInput input = reviewWriter.prepareRefine(userId, reviewId, findingId);
        String refinedText = reviewAiClient.refine(input);
        return new RefineResponse(findingId, refinedText, input.rawText(),
                ReviewMessageResponse.guide(refinedText.isEmpty() ? NOTHING_TO_APPLY_GUIDE : previewGuide(input.sectionLabel())));
    }

    private String previewGuide(String section) {
        String location = section == null || section.isBlank() ? "" : "본문 ‘" + section + "’의 ";
        return "여기 적은 내용만으로 문서 문장을 다듬었어요. 첫 줄은 " + location + "짚은 문장을 대신하고, 나머지는 그 아래에 들어가요. "
                + "비교해 보고 [넣기]나 [취소]를 눌러 주세요.";
    }

    // REFINED는 미리보기에서 고친 문장을 받고(모두 지웠으면 400), RAW는 서버가 저장된 답으로 만든다
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ApplyResponse apply(Long userId, Long reviewId, Long findingId, ApplyType type, String text) {
        String appliedText = null;
        if (type == ApplyType.REFINED) {
            if (text == null || text.isBlank()) {
                throw new ReviewException(ReviewErrorCode.APPLY_TEXT_REQUIRED);
            }
            appliedText = text.strip().replace("\r\n", "\n");
        }
        return reviewWriter.apply(userId, reviewId, findingId, type, appliedText);
    }

    private ReviewMessageResponse createFollowUp(Long findingId, SavedAnswer saved) {
        try {
            return createAiMessage(findingId, saved.followUpInput());
        } catch (RuntimeException e) {
            // 답은 이미 저장됐다. AI 말만 없을 뿐이니 실패로 응답하지 않는다(실패로 보이면 같은 답을 다시 보내 중복된다)
            log.warn("AI 답변 없이 응답 [findingId={}, error={}]", findingId, e.getMessage(), e);
            return null;
        }
    }

    // 마무리 말에는 다음에 할 일을 붙인다(붙이는 문구에도 물음표를 쓰지 않는다: ReviewMessage.isAiClosing)
    private ReviewMessageResponse createAiMessage(Long findingId, FollowUpInput input) {
        FollowUpResult result = reviewAiClient.followUp(input);
        String content = switch (result.decision()) {
            case ASK_FOLLOWUP, REDIRECT -> result.message();
            case CLOSE_SUMMARY -> result.message() + "\n" + SUMMARY_GUIDE;
            case CLOSE_GENTLY -> result.message() + "\n" + GENTLE_GUIDE;
        };
        return reviewWriter.saveAiMessage(findingId, input.answerId(), content);
    }

    private void validateAnswerLength(String content) {
        int length = content.codePointCount(0, content.length());
        if (length > reviewProperties.getMaxAnswerLength()) {
            throw ReviewLengthException.answerTooLong(reviewProperties.getMaxAnswerLength());
        }
    }
}
