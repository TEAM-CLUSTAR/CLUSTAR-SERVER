package org.project.domain.review.service;

import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.project.domain.memo.entity.Memo;
import org.project.domain.memo.event.MemoTextUpdatedEvent;
import org.project.domain.memo.repository.MemoRepository;
import org.project.domain.review.ai.dto.DialogueLine;
import org.project.domain.review.ai.dto.FollowUpInput;
import org.project.domain.review.ai.dto.QuestionAnswers;
import org.project.domain.review.ai.dto.RefineInput;
import org.project.domain.review.ai.dto.ResolvedGap;
import org.project.domain.review.config.ReviewProperties;
import org.project.domain.review.dto.request.ApplyType;
import org.project.domain.review.dto.response.ApplyResponse;
import org.project.domain.review.dto.response.FindingResponse;
import org.project.domain.review.dto.response.ReviewMessageResponse;
import org.project.domain.review.dto.response.ReviewResponse;
import org.project.domain.review.entity.FindingStatus;
import org.project.domain.review.entity.Review;
import org.project.domain.review.entity.ReviewFinding;
import org.project.domain.review.entity.ReviewMessage;
import org.project.domain.review.entity.ReviewMessageRole;
import org.project.domain.review.entity.ReviewStatus;
import org.project.domain.review.repository.ReviewFindingRepository;
import org.project.domain.review.repository.ReviewMessageRepository;
import org.project.domain.review.repository.ReviewRepository;
import org.project.domain.review.support.AnchorTextLocator;
import org.project.domain.review.support.AppliedTextInserter;
import org.project.domain.review.support.ValidFindingDraft;
import org.project.global.exception.domainException.MemoException;
import org.project.global.exception.domainException.ReviewException;
import org.project.global.exception.errorcode.MemoErrorCode;
import org.project.global.exception.errorcode.ReviewErrorCode;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

// 검토 DB 쓰기만 모아 둔 곳.
// AI 호출(수 초)은 서비스에서 트랜잭션 밖에서 하고, 저장만 여기서 짧은 트랜잭션으로 처리한다
@Component
@RequiredArgsConstructor
@Transactional
public class ReviewWriter {

    // 원본 문서가 v1이므로 첫 검토는 v2
    private static final int ORIGINAL_VERSION = 1;

    private final MemoRepository memoRepository;
    private final ReviewRepository reviewRepository;
    private final ReviewFindingRepository findingRepository;
    private final ReviewMessageRepository messageRepository;
    private final EntityManager entityManager;
    private final ReviewProperties reviewProperties;
    private final ApplicationEventPublisher eventPublisher;

    // 사용자 답을 저장하고 카드를 '답하는 중'으로 바꾼다.
    // 대화가 아직 마무리되지 않았으면 답을 판정할 재료를 함께 돌려준다(AI 호출은 트랜잭션 밖에서 한다)
    public SavedAnswer saveAnswer(Long userId, Long reviewId, Long findingId, String content) {
        lockFinding(findingId);
        ReviewFinding finding = getAnswerableFinding(userId, reviewId, findingId);

        ReviewMessage answer = messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.USER, content));
        finding.markAnswering();

        List<ReviewMessage> messages = messageRepository.findByFindingIdInOrderByIdAsc(List.of(findingId));
        FollowUpInput followUpInput = isClosed(messages) ? null : toFollowUpInput(finding, messages);
        return new SavedAnswer(ReviewMessageResponse.from(answer), finding.getStatus(), followUpInput);
    }

    @Transactional(readOnly = true)
    public FollowUpInput prepareFollowUp(Long userId, Long reviewId, Long findingId) {
        ReviewFinding finding = getAnswerableFinding(userId, reviewId, findingId);
        List<ReviewMessage> messages = messageRepository.findByFindingIdInOrderByIdAsc(List.of(findingId));
        if (messages.isEmpty() || isClosed(messages)
                || messages.get(messages.size() - 1).getRole() != ReviewMessageRole.USER) {
            throw new ReviewException(ReviewErrorCode.FOLLOW_UP_UNAVAILABLE);
        }
        return toFollowUpInput(finding, messages);
    }

    private boolean isClosed(List<ReviewMessage> messages) {
        return messages.stream().anyMatch(ReviewMessage::isAiClosing);
    }

    // 다듬기 재료를 모은다(쓰기 없음). 대화를 순서대로 보며 AI 후속 질문이 나오면 새 질문으로 넘기고,
    // 사용자 답은 직전 질문에 붙인다. 답이 없는 질문과 AI의 마무리 말은 뺀다
    @Transactional(readOnly = true)
    public RefineInput prepareRefine(Long userId, Long reviewId, Long findingId) {
        ReviewFinding finding = getAnswerableFinding(userId, reviewId, findingId);
        List<ReviewMessage> messages = messageRepository.findByFindingIdInOrderByIdAsc(List.of(findingId));

        List<QuestionAnswers> questionAnswers = new ArrayList<>();
        String currentQuestion = finding.getQuestion();
        List<String> currentAnswers = new ArrayList<>();
        for (ReviewMessage message : messages) {
            if (message.isAiClosing()) {
                continue;
            }
            if (message.isAiQuestion()) {
                addIfAnswered(questionAnswers, currentQuestion, currentAnswers);
                currentQuestion = message.getContent();
                currentAnswers = new ArrayList<>();
            } else {
                currentAnswers.add(message.getContent());
            }
        }
        addIfAnswered(questionAnswers, currentQuestion, currentAnswers);

        if (questionAnswers.isEmpty()) {
            throw new ReviewException(ReviewErrorCode.ANSWER_REQUIRED);
        }
        Memo memo = finding.getReview().getMemo();
        return new RefineInput(memo.getId(), memo.getContent(), finding.getSectionLabel(), finding.getAnchorText(), questionAnswers);
    }

    private void addIfAnswered(List<QuestionAnswers> questionAnswers, String question, List<String> answers) {
        if (!answers.isEmpty()) {
            questionAnswers.add(new QuestionAnswers(question, List.copyOf(answers)));
        }
    }

    // 답을 판정하는 몇 초 사이 카드를 반영했거나 검토가 끝났으면(종료·다시 검토) 답할 곳이 없으니 저장하지 않고 null.
    // 그사이 새 답이 왔거나 다른 요청이 먼저 저장했을 때(마지막 대화가 answerId가 아님)도 null
    public ReviewMessageResponse saveAiMessage(Long findingId, Long answerId, String content) {
        lockFinding(findingId);
        ReviewFinding finding = findingRepository.findById(findingId)
                .orElseThrow(() -> new ReviewException(ReviewErrorCode.FINDING_NOT_FOUND));
        // 같은 요청에서 답을 저장할 때 읽어 둔 카드·검토가 캐시에 남아 있으므로(open-in-view) DB에서 다시 읽는다
        entityManager.refresh(finding);
        entityManager.refresh(finding.getReview());
        Memo memo = finding.getReview().getMemo();
        entityManager.refresh(memo);
        if (!finding.getReview().isActive() || finding.isApplied() || Boolean.TRUE.equals(memo.getIsDeleted())
                || !isLastMessage(findingId, answerId)) {
            return null;
        }
        return ReviewMessageResponse.from(messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.AI, content)));
    }

    private boolean isLastMessage(Long findingId, Long messageId) {
        List<ReviewMessage> messages = messageRepository.findByFindingIdInOrderByIdAsc(List.of(findingId));
        return !messages.isEmpty() && messages.get(messages.size() - 1).getId().equals(messageId);
    }

    // 다듬은 문장은 짚은 문장을 대신하고, 원문은 짚은 문장 다음 줄에 넣는다. 카드를 '반영됨'으로 바꾼다. 재임베딩 이벤트도 낸다.
    // 같은 카드를 두 번 반영하지 않도록 카드 행을, 같은 메모에 동시에 반영해도 본문이 덮어써지지 않도록 메모 행을 잠근다
    public ApplyResponse apply(Long userId, Long reviewId, Long findingId, ApplyType type, String text) {
        ReviewFinding finding = lockForEdit(userId, reviewId, findingId);
        Memo memo = finding.getReview().getMemo();
        if (finding.isApplied()) {
            throw new ReviewException(ReviewErrorCode.FINDING_ALREADY_APPLIED);
        }
        // 다듬은 문장이든 원문이든 내 답이 1개 이상 있어야 반영할 수 있다(API를 바로 불러도 막힌다)
        if (messageRepository.countByFindingIdAndRole(findingId, ReviewMessageRole.USER) == 0) {
            throw new ReviewException(ReviewErrorCode.ANSWER_REQUIRED);
        }

        if (type == ApplyType.RAW) {
            String rawText = rawAnswers(findingId);
            String newContent = AppliedTextInserter.insertAfterAnchorLine(memo.getContent(), finding.getSectionLabel(), finding.getAnchorText(), rawText)
                    .orElseThrow(() -> new ReviewException(ReviewErrorCode.ANCHOR_NOT_FOUND));
            finding.apply(rawText);
            return updateContent(userId, finding, newContent);
        }

        AppliedTextInserter.Replaced replaced = AppliedTextInserter
                .replaceAnchor(memo.getContent(), finding.getSectionLabel(), finding.getAnchorText(), text)
                .orElseThrow(() -> new ReviewException(ReviewErrorCode.ANCHOR_NOT_FOUND));
        finding.applyReplacing(text, replaced.originalLine());
        return updateContent(userId, finding, replaced.content());
    }

    public ApplyResponse undo(Long userId, Long reviewId, Long findingId) {
        ReviewFinding finding = lockForEdit(userId, reviewId, findingId);
        if (!finding.isApplied()) {
            throw new ReviewException(ReviewErrorCode.UNDO_CONFLICT);
        }
        String content = finding.getReview().getMemo().getContent();
        // 원래 문장이 남아 있지 않은 카드: [원문 그대로 넣기]거나, 문장을 바꾸지 않고 아래에 넣던 때 반영한 카드
        Optional<String> removed = finding.getReplacedText() == null
                ? AppliedTextInserter.removeAfterAnchorLine(content, finding.getSectionLabel(),
                        finding.getAnchorText(), finding.getAppliedText())
                : AppliedTextInserter.restoreAnchor(content, finding.getSectionLabel(), finding.getAnchorText(),
                        finding.getAppliedText(), finding.getReplacedText());
        String restored = removed
                .orElseThrow(() -> new ReviewException(ReviewErrorCode.UNDO_CONFLICT));
        finding.undoApply();
        return updateContent(userId, finding, restored);
    }

    private void lockFinding(Long findingId) {
        findingRepository.lockById(findingId)
                .orElseThrow(() -> new ReviewException(ReviewErrorCode.FINDING_NOT_FOUND));
    }

    private ReviewFinding lockForEdit(Long userId, Long reviewId, Long findingId) {
        lockFinding(findingId);
        ReviewFinding finding = findInReview(findingRepository.findById(findingId), reviewId);
        Review review = finding.getReview();
        lockMemo(review.getMemo().getId());
        entityManager.refresh(review);
        if (!review.isActive()) {
            throw new ReviewException(ReviewErrorCode.REVIEW_NOT_FOUND);
        }
        validateMyMemo(review.getMemo(), userId);
        return finding;
    }

    private ApplyResponse updateContent(Long userId, ReviewFinding finding, String newContent) {
        Memo memo = finding.getReview().getMemo();
        memo.update(memo.getTitle(), newContent);
        // updatedAt을 응답에 담기 위해 flush(기존 메모 수정 API와 같은 방식)
        memoRepository.flush();
        // 검색·추천이 새 본문을 보도록 기존 재임베딩 리스너에 맡긴다(커밋 후 비동기)
        eventPublisher.publishEvent(new MemoTextUpdatedEvent(memo.getId(), userId));

        return ApplyResponse.of(memo, finding);
    }

    // 메모 행 잠금. MemoRepository는 건드리지 않고 같은 방식(네이티브 FOR UPDATE)으로 잠근다
    private void lockMemo(Long memoId) {
        entityManager.createNativeQuery("SELECT memo_id FROM memo WHERE memo_id = :memoId FOR UPDATE")
                .setParameter("memoId", memoId)
                .getResultList();
    }

    // 검토 저장용 메모 잠금. 잠근 시점의 휴지통 여부를 DB에서 바로 읽는다(먼저 읽어 둔 엔티티는 옛 상태일 수 있다)
    private void lockLiveMemo(Long memoId, long stopGeneration) {
        List<?> rows = entityManager
                .createNativeQuery("SELECT is_deleted, coalesce(review_stop_generation, 0) FROM memo WHERE memo_id = :memoId FOR UPDATE")
                .setParameter("memoId", memoId)
                .getResultList();
        if (rows.isEmpty()) {
            throw new MemoException(MemoErrorCode.MEMO_NOT_FOUND);
        }
        Object[] row = (Object[]) rows.get(0);
        if (Boolean.TRUE.equals(row[0])) {
            throw new ReviewException(ReviewErrorCode.MEMO_IN_TRASH);
        }
        if (((Number) row[1]).longValue() != stopGeneration) {
            throw new ReviewException(ReviewErrorCode.REVIEW_STOPPED);
        }
    }

    // 내 답 원문: 보낸 순서대로 줄바꿈으로 잇는다(다듬기 응답의 rawText와 같은 규칙)
    private String rawAnswers(Long findingId) {
        List<String> answers = messageRepository.findByFindingIdInOrderByIdAsc(List.of(findingId)).stream()
                .filter(message -> message.getRole() == ReviewMessageRole.USER)
                .map(ReviewMessage::getContent)
                .toList();
        return String.join("\n", answers);
    }

    // 카드가 이 검토의 것인지 → 검토가 진행 중인지 → 메모가 살아 있고 내 것인지 → 아직 반영 전인지
    private ReviewFinding getAnswerableFinding(Long userId, Long reviewId, Long findingId) {
        ReviewFinding finding = findInReview(findingRepository.findById(findingId), reviewId);
        validateAnswerable(finding, finding.getReview().getMemo(), userId);
        return finding;
    }

    private ReviewFinding findInReview(Optional<ReviewFinding> found, Long reviewId) {
        return found
                .filter(finding -> finding.getReview().getId().equals(reviewId))
                .orElseThrow(() -> new ReviewException(ReviewErrorCode.FINDING_NOT_FOUND));
    }

    private void validateAnswerable(ReviewFinding finding, Memo memo, Long userId) {
        if (!finding.getReview().isActive()) {
            throw new ReviewException(ReviewErrorCode.REVIEW_NOT_FOUND);
        }
        validateMyMemo(memo, userId);
        if (finding.isApplied()) {
            throw new ReviewException(ReviewErrorCode.FINDING_ALREADY_APPLIED);
        }
    }

    private FollowUpInput toFollowUpInput(ReviewFinding finding, List<ReviewMessage> messages) {
        Memo memo = finding.getReview().getMemo();
        List<DialogueLine> dialogue = new ArrayList<>();
        dialogue.add(new DialogueLine(ReviewMessageRole.AI, finding.getQuestion()));
        messages.forEach(message -> dialogue.add(new DialogueLine(message.getRole(), message.getContent())));
        long askedCount = messages.stream().filter(ReviewMessage::isAiQuestion).count();
        return new FollowUpInput(
                memo.getId(),
                messages.get(messages.size() - 1).getId(),
                memo.getTitle(),
                memo.getContent(),
                finding.getSectionLabel(),
                finding.getAnchorText(),
                finding.getReason(),
                finding.getEvidence(),
                dialogue,
                askedCount < reviewProperties.getMaxFollowUps()
        );
    }

    public ReviewResponse saveNewReview(Long memoId, long stopGeneration, String content, List<ValidFindingDraft> drafts) {
        // AI가 분석하는 사이 다른 요청이 먼저 저장했거나 메모가 휴지통으로 갔을 수 있다.
        // 메모를 잠근 뒤 다시 확인해야, 동시에 들어온 요청이 둘 다 통과해 진행 중 검토가 2개 생기지 않는다
        lockLiveMemo(memoId, stopGeneration);
        if (reviewRepository.findByMemoIdAndStatus(memoId, ReviewStatus.ACTIVE).isPresent()) {
            throw new ReviewException(ReviewErrorCode.REVIEW_ALREADY_IN_PROGRESS);
        }

        int version = reviewRepository.findLatestVersion(memoId).orElse(ORIGINAL_VERSION) + 1;
        Review review = reviewRepository.save(
                Review.start(memoRepository.getReferenceById(memoId), version, content));

        List<ReviewFinding> findings = new ArrayList<>();
        for (int i = 0; i < drafts.size(); i++) {
            ValidFindingDraft draft = drafts.get(i);
            findings.add(ReviewFinding.create(
                    review,
                    i + 1,
                    draft.category(),
                    draft.sectionLabel(),
                    draft.anchorText(),
                    draft.title(),
                    draft.reason(),
                    draft.evidence(),
                    draft.question()
            ));
        }
        findingRepository.saveAll(findings);

        return ReviewResponse.of(review, findings.stream()
                .map(finding -> FindingResponse.of(finding, List.of()))
                .toList());
    }

    // 다시 검토 재료(쓰기 없음): 지금 본문과, 반영하지 않은 카드의 문장
    @Transactional(readOnly = true)
    public RerunInput prepareRerun(Long userId, Long reviewId) {
        Review review = getActiveReview(reviewId);
        Memo memo = review.getMemo();
        validateMyMemo(memo, userId);

        List<String> excludedAnchors = findingRepository.findByReviewIdOrderByNumberAsc(reviewId).stream()
                .filter(finding -> !finding.isApplied())
                .map(ReviewFinding::getAnchorText)
                .toList();
        // 반영한 카드는 새 버전으로 옮기지 않으므로, 이전 버전들까지 모아 AI에게 '이미 반영한 빈틈'으로 알린다
        List<ResolvedGap> resolvedGaps = findingRepository
                .findByReview_Memo_IdAndStatusOrderByIdAsc(memo.getId(), FindingStatus.APPLIED).stream()
                .map(finding -> new ResolvedGap(finding.getTitle(), finding.getAnchorText(), finding.getAppliedText()))
                .toList();
        return new RerunInput(memo.getId(), memo.getReviewStopGeneration(), memo.getTitle(), memo.getContent(), excludedAnchors, resolvedGaps);
    }

    // 다시 검토 저장: 지금 버전은 종료로 남기고 새 버전을 만든다.
    // 반영 안 한 카드는 대화째 새 버전으로 복사(AI 결과와 상관없이 항상 다시 나온다), AI가 찾은 새 빈틈은 추가.
    // 반영한 카드는 옮기지 않는다(그 문장은 이미 본문에 들어가 있다). 카드 번호는 본문 순서로 다시 매긴다
    public ReviewResponse saveRerun(Long memoId, long stopGeneration, Long reviewId, String content, List<ValidFindingDraft> drafts, int maxFindings) {
        // 메모를 먼저 잠그고 나서 검토·카드를 읽는다. 동시에 누른 다른 요청이 이미 끝낸 버전이면 여기서 걸러진다
        lockLiveMemo(memoId, stopGeneration);
        Review previous = reviewRepository.findById(reviewId)
                .orElseThrow(() -> new ReviewException(ReviewErrorCode.REVIEW_NOT_FOUND));
        // 요청 하나가 영속성 컨텍스트를 끝까지 쓰므로(open-in-view) 준비 단계에서 읽어 둔 옛 상태가 남아 있다. DB에서 다시 읽는다
        entityManager.refresh(previous);
        if (!previous.isActive() || !previous.getMemo().getId().equals(memoId)) {
            throw new ReviewException(ReviewErrorCode.REVIEW_NOT_FOUND);
        }

        List<ReviewFinding> findings = findingRepository.findByReviewIdOrderByNumberAsc(reviewId);
        findings.forEach(entityManager::refresh);
        List<ReviewFinding> carried = findings.stream()
                .filter(finding -> !finding.isApplied())
                .toList();
        Set<String> carriedAnchors = carried.stream().map(ReviewFinding::getAnchorText).collect(Collectors.toSet());
        // 남은 카드를 우선 채우고, 빈자리만큼만 새 빈틈을 받는다(AI가 같은 문장을 또 짚었으면 버림)
        List<ValidFindingDraft> newDrafts = drafts.stream()
                .filter(draft -> !carriedAnchors.contains(draft.anchorText()))
                .limit(Math.max(0, maxFindings - carried.size()))
                .toList();

        previous.end();
        Memo memo = previous.getMemo();
        int version = reviewRepository.findLatestVersion(memo.getId()).orElse(ORIGINAL_VERSION) + 1;
        Review next = reviewRepository.save(Review.start(memo, version, content));

        List<Slot> slots = new ArrayList<>();
        carried.forEach(finding -> slots.add(new Slot(positionOf(content, finding.getSectionLabel(), finding.getAnchorText()), finding, null)));
        newDrafts.forEach(draft -> slots.add(new Slot(positionOf(content, draft.sectionLabel(), draft.anchorText()), null, draft)));
        slots.sort(Comparator.comparingInt(Slot::position));

        Map<Long, List<ReviewMessage>> carriedMessages = findMessagesOf(carried);
        List<FindingResponse> responses = new ArrayList<>();
        for (int i = 0; i < slots.size(); i++) {
            Slot slot = slots.get(i);
            ReviewFinding finding = slot.carried() != null
                    ? slot.carried().copyTo(next, i + 1)
                    : createFinding(next, i + 1, slot.draft());
            findingRepository.save(finding);

            List<ReviewMessageResponse> messages = slot.carried() == null
                    ? List.of()
                    : copyMessages(carriedMessages.getOrDefault(slot.carried().getId(), List.of()), finding);
            responses.add(FindingResponse.of(finding, messages));
        }
        return ReviewResponse.of(next, responses);
    }

    // 새 버전 카드 한 장의 자리: 옮긴 카드(carried) 또는 새 빈틈(draft) 중 하나
    private record Slot(int position, ReviewFinding carried, ValidFindingDraft draft) {
    }

    // 본문에서의 위치. 옮긴 카드인데 본문에서 문장이 사라졌으면(다른 탭에서 고침 등) 맨 뒤로 보낸다
    private int positionOf(String content, String sectionLabel, String anchorText) {
        return AnchorTextLocator.locate(content, sectionLabel, anchorText)
                .map(AnchorTextLocator.Located::start)
                .orElse(Integer.MAX_VALUE);
    }

    private Map<Long, List<ReviewMessage>> findMessagesOf(List<ReviewFinding> findings) {
        if (findings.isEmpty()) {
            return Map.of();
        }
        return messageRepository.findByFindingIdInOrderByIdAsc(findings.stream().map(ReviewFinding::getId).toList())
                .stream()
                .collect(Collectors.groupingBy(message -> message.getFinding().getId()));
    }

    // 이전 버전 대화는 그대로 두고 새 카드에 같은 순서로 복사한다
    private List<ReviewMessageResponse> copyMessages(List<ReviewMessage> messages, ReviewFinding target) {
        return messages.stream()
                .map(message -> messageRepository.save(ReviewMessage.of(target, message.getRole(), message.getContent())))
                .map(ReviewMessageResponse::from)
                .toList();
    }

    private ReviewFinding createFinding(Review review, int number, ValidFindingDraft draft) {
        return ReviewFinding.create(review, number, draft.category(), draft.sectionLabel(), draft.anchorText(),
                draft.title(), draft.reason(), draft.evidence(), draft.question());
    }

    private Review getActiveReview(Long reviewId) {
        return reviewRepository.findById(reviewId)
                .filter(Review::isActive)
                .orElseThrow(() -> new ReviewException(ReviewErrorCode.REVIEW_NOT_FOUND));
    }

    private void validateMyMemo(Memo memo, Long userId) {
        if (Boolean.TRUE.equals(memo.getIsDeleted())) {
            throw new MemoException(MemoErrorCode.MEMO_NOT_FOUND);
        }
        if (!memo.getUser().getId().equals(userId)) {
            throw new MemoException(MemoErrorCode.FORBIDDEN_MEMO);
        }
    }
}
