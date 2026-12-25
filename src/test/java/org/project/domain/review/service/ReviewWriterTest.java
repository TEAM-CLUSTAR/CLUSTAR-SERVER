package org.project.domain.review.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.project.domain.memo.entity.Memo;
import org.project.domain.memo.repository.MemoRepository;
import org.project.domain.memo.event.MemoTextUpdatedEvent;
import org.project.domain.review.config.ReviewProperties;
import org.project.domain.review.ai.dto.DialogueLine;
import org.project.domain.review.ai.dto.QuestionAnswers;
import org.project.domain.review.ai.dto.ResolvedGap;
import org.project.domain.review.dto.request.ApplyType;
import org.project.domain.review.dto.response.ApplyResponse;
import org.project.domain.review.ai.dto.RefineInput;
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
import org.project.domain.review.support.ValidFindingDraft;
import org.project.domain.user.entity.User;
import org.project.domain.user.repository.UserRepository;
import org.project.global.config.querydsl.QuerydslTestConfig;
import org.project.global.exception.domainException.MemoException;
import org.project.global.exception.domainException.ReviewException;
import org.project.global.exception.errorcode.MemoErrorCode;
import org.project.global.exception.errorcode.ReviewErrorCode;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import java.time.LocalDateTime;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@RecordApplicationEvents
@ActiveProfiles("test")
@Import({QuerydslTestConfig.class, ReviewWriter.class, ReviewProperties.class})
@DisplayName("ReviewWriter 테스트")
class ReviewWriterTest {

    @Autowired
    private ReviewWriter reviewWriter;
    @Autowired
    private ReviewRepository reviewRepository;
    @Autowired
    private ReviewFindingRepository findingRepository;
    @Autowired
    private MemoRepository memoRepository;
    @Autowired
    private UserRepository userRepository;

    @Test
    void stopRejectsLateAnalysisButAllowsNewStart() {
        Memo memo = saveMemo();
        assertThat(reviewRepository.stopAnalysis(memo.getId(), memo.getUser().getId())).isOne();
        assertThatThrownBy(() -> reviewWriter.saveNewReview(memo.getId(), 0L, "본문", List.of()))
                .extracting("errorCode").isEqualTo(ReviewErrorCode.REVIEW_STOPPED);
        assertThat(reviewRepository.findLatestVersion(memo.getId())).isEmpty();
        assertThat(reviewWriter.saveNewReview(memo.getId(), 1L, "본문", List.of()).version()).isEqualTo(2);
    }

    @Test
    void stoppedRerunKeepsActiveReview() {
        ReviewFinding finding = saveActiveFinding();
        Long memoId = memoIdOf(finding.getReview());
        assertThat(reviewRepository.stopAnalysis(memoId, -1L)).isZero();
        reviewRepository.stopAnalysis(memoId, userIdOf(finding));
        assertThatThrownBy(() -> reviewWriter.saveRerun(memoId, 0L, reviewIdOf(finding), "본문", List.of(), 10))
                .extracting("errorCode").isEqualTo(ReviewErrorCode.REVIEW_STOPPED);
        assertThat(reviewRepository.findByMemoIdAndStatus(memoId, ReviewStatus.ACTIVE).orElseThrow().getId())
                .isEqualTo(reviewIdOf(finding));
    }

    @Test
    void legacyCategoryIsDisplayedInKorean() {
        Review review = reviewRepository.save(Review.start(saveMemo(), 2, "본문"));
        ReviewFinding legacy = ReviewFinding.create(review, 1, "CRITERIA", "", "본문", "제목", "이유", "근거", "질문");
        assertThat(FindingResponse.of(legacy, List.of()).category()).isEqualTo("판단 기준");
    }

    @Test
    @DisplayName("처음 검토하면 v2로 저장하고, 본문 스냅샷과 번호 매긴 카드를 함께 저장한다")
    void firstReview_savesVersionTwoWithNumberedFindings() {
        Memo memo = saveMemo();

        ReviewResponse response = reviewWriter.saveNewReview(memo.getId(), 0L, "분석한 본문", List.of(
                draft("첫 문장."), draft("둘째 문장.")
        ));

        assertThat(response.version()).isEqualTo(2);
        assertThat(response.findings()).extracting(f -> f.number()).containsExactly(1, 2);
        assertThat(response.findings()).allSatisfy(f -> {
            assertThat(f.findingId()).isNotNull();
            assertThat(f.status()).isEqualTo(FindingStatus.OPEN);
            assertThat(f.messages()).isEmpty();
        });

        Review saved = reviewRepository.findById(response.reviewId()).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(ReviewStatus.ACTIVE);
        assertThat(saved.getContentSnapshot()).isEqualTo("분석한 본문");
        assertThat(findingRepository.findByReviewIdOrderByNumberAsc(saved.getId())).hasSize(2);
    }

    @Test
    @DisplayName("종료한 v3가 있으면 다음 검토는 v4가 된다")
    void afterEndedVersion_continuesNumbering() {
        Memo memo = saveMemo();
        Review ended = Review.start(memo, 3, "이전 본문");
        ReflectionTestUtils.setField(ended, "status", ReviewStatus.ENDED);
        reviewRepository.save(ended);

        ReviewResponse response = reviewWriter.saveNewReview(memo.getId(), 0L, "본문", List.of());

        assertThat(response.version()).isEqualTo(4);
        assertThat(response.findings()).isEmpty();
    }

    @Test
    @DisplayName("분석하는 사이 다른 요청이 먼저 검토를 만들었으면 REVIEW_ALREADY_IN_PROGRESS")
    void activeReviewExists_throws() {
        Memo memo = saveMemo();
        reviewRepository.save(Review.start(memo, 2, "본문"));

        assertThatThrownBy(() -> reviewWriter.saveNewReview(memo.getId(), 0L, "본문", List.of()))
                .isInstanceOf(ReviewException.class)
                .extracting("errorCode")
                .isEqualTo(ReviewErrorCode.REVIEW_ALREADY_IN_PROGRESS);
    }

    @Test
    @DisplayName("분석하는 사이 메모가 휴지통으로 갔으면 MEMO_IN_TRASH이고 검토를 저장하지 않는다")
    void trashedWhileAnalyzing_throws() {
        Memo memo = saveMemo();
        memoRepository.moveToTrash(memo.getId(), LocalDateTime.now());

        assertThatThrownBy(() -> reviewWriter.saveNewReview(memo.getId(), 0L, "본문", List.of(draft("첫 문장."))))
                .isInstanceOf(ReviewException.class)
                .extracting("errorCode")
                .isEqualTo(ReviewErrorCode.MEMO_IN_TRASH);
        assertThat(reviewRepository.findLatestVersion(memo.getId())).isEmpty();
    }

    @Nested
    @DisplayName("답 저장")
    class SaveAnswer {

        @Autowired
        private ReviewMessageRepository messageRepository;
        @Autowired
        private TestEntityManager em;

        @Test
        @DisplayName("첫 답이면 답을 저장하고 '답하는 중'으로 바꾸며, 후속 질문에 쓸 재료를 돌려준다")
        void firstAnswer_savesAndReturnsFollowUpInput() {
            ReviewFinding finding = saveActiveFinding();

            SavedAnswer saved = reviewWriter.saveAnswer(userIdOf(finding), reviewIdOf(finding), finding.getId(), "1~2학년이 제일 많이 사서");

            assertThat(saved.answer().role()).isEqualTo(ReviewMessageRole.USER);
            assertThat(saved.answer().content()).isEqualTo("1~2학년이 제일 많이 사서");
            assertThat(saved.status()).isEqualTo(FindingStatus.ANSWERING);
            assertThat(saved.followUpInput()).isNotNull();
            assertThat(saved.followUpInput().answerId()).isEqualTo(saved.answer().messageId());
            assertThat(saved.followUpInput().canAsk()).isTrue();
            assertThat(saved.followUpInput().dialogue()).containsExactly(
                    new DialogueLine(ReviewMessageRole.AI, "질문"),
                    new DialogueLine(ReviewMessageRole.USER, "1~2학년이 제일 많이 사서"));
            assertThat(saved.followUpInput().memoContent()).isEqualTo("본문");
            assertThat(findingRepository.findById(finding.getId()).orElseThrow().getStatus()).isEqualTo(FindingStatus.ANSWERING);
        }

        @Test
        @DisplayName("후속 질문에 답하면 대화 전체를 돌려주고, 두 번 물은 뒤에는 더 묻지 못하게 한다")
        void laterAnswer_returnsWholeDialogueAndLimitsQuestions() {
            ReviewFinding finding = saveActiveFinding();
            answerAndReply(finding, "첫 답", "후속 질문?");

            SavedAnswer second = reviewWriter.saveAnswer(userIdOf(finding), reviewIdOf(finding), finding.getId(), "둘째 답");
            reviewWriter.saveAiMessage(finding.getId(), second.answer().messageId(), "또 질문?");
            SavedAnswer third = reviewWriter.saveAnswer(userIdOf(finding), reviewIdOf(finding), finding.getId(), "셋째 답");

            assertThat(second.followUpInput().canAsk()).isTrue();
            assertThat(second.followUpInput().dialogue()).extracting(DialogueLine::content)
                    .containsExactly("질문", "첫 답", "후속 질문?", "둘째 답");
            assertThat(third.followUpInput().canAsk()).isFalse();
        }

        @Test
        @DisplayName("AI가 마무리한 뒤의 답은 저장만 하고 판정 재료를 돌려주지 않는다")
        void answerAfterClosing_hasNoFollowUpInput() {
            ReviewFinding finding = saveActiveFinding();
            answerAndReply(finding, "첫 답", "많이 사는 학년을 고르셨군요.");

            SavedAnswer saved = reviewWriter.saveAnswer(userIdOf(finding), reviewIdOf(finding), finding.getId(), "덧붙인 답");

            assertThat(saved.followUpInput()).isNull();
            assertThatThrownBy(() -> reviewWriter.prepareFollowUp(userIdOf(finding), reviewIdOf(finding), finding.getId()))
                    .extracting("errorCode").isEqualTo(ReviewErrorCode.FOLLOW_UP_UNAVAILABLE);
        }

        @Test
        @DisplayName("AI 말을 대화에 저장한다. 이미 저장됐으면 같은 답에 또 저장하지 않고, 다시 시도도 막는다")
        void saveAiMessage() {
            ReviewFinding finding = saveActiveFinding();
            Long answerId = reviewWriter.saveAnswer(userIdOf(finding), reviewIdOf(finding), finding.getId(), "첫 답").answer().messageId();
            assertThat(reviewWriter.prepareFollowUp(userIdOf(finding), reviewIdOf(finding), finding.getId()).answerId())
                    .isEqualTo(answerId);

            ReviewMessageResponse message = reviewWriter.saveAiMessage(finding.getId(), answerId, "후속 질문?");

            assertThat(message.role()).isEqualTo(ReviewMessageRole.AI);
            assertThat(message.content()).isEqualTo("후속 질문?");
            assertThat(reviewWriter.saveAiMessage(finding.getId(), answerId, "늦은 질문?")).isNull();
            assertThatThrownBy(() -> reviewWriter.prepareFollowUp(userIdOf(finding), reviewIdOf(finding), finding.getId()))
                    .extracting("errorCode").isEqualTo(ReviewErrorCode.FOLLOW_UP_UNAVAILABLE);
            assertThat(messageRepository.findByFindingIdInOrderByIdAsc(List.of(finding.getId())))
                    .extracting(ReviewMessage::getContent).containsExactly("첫 답", "후속 질문?");
        }

        @Test
        @DisplayName("판정하는 사이 새 답이 왔으면 앞 답에 대한 AI 말은 저장하지 않는다")
        void saveAiMessage_newerAnswer_returnsNull() {
            ReviewFinding finding = saveActiveFinding();
            Long firstId = reviewWriter.saveAnswer(userIdOf(finding), reviewIdOf(finding), finding.getId(), "첫 답").answer().messageId();
            SavedAnswer second = reviewWriter.saveAnswer(userIdOf(finding), reviewIdOf(finding), finding.getId(), "이어서 적은 답");

            assertThat(reviewWriter.saveAiMessage(finding.getId(), firstId, "앞 답 질문?")).isNull();
            assertThat(reviewWriter.saveAiMessage(finding.getId(), second.answer().messageId(), "둘 다 본 질문?")).isNotNull();
        }

        private void answerAndReply(ReviewFinding finding, String answer, String aiMessage) {
            SavedAnswer saved = reviewWriter.saveAnswer(userIdOf(finding), reviewIdOf(finding), finding.getId(), answer);
            reviewWriter.saveAiMessage(finding.getId(), saved.answer().messageId(), aiMessage);
        }

        @Test
        @DisplayName("질문을 기다리는 사이 카드를 반영했으면 질문을 저장하지 않고 null을 돌려준다")
        void saveAiMessage_appliedFinding_returnsNull() {
            ReviewFinding finding = saveActiveFinding();
            Long answerId = messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.USER, "첫 답")).getId();
            finding.apply("반영한 문장");

            ReviewMessageResponse message = reviewWriter.saveAiMessage(finding.getId(), answerId, "후속 질문?");

            assertThat(message).isNull();
            assertThat(messageRepository.countByFindingIdAndRole(finding.getId(), ReviewMessageRole.AI)).isZero();
        }

        @Test
        @DisplayName("질문을 기다리는 사이 검토가 끝났으면(종료·다시 검토) 질문을 저장하지 않고 null을 돌려준다")
        void saveAiMessage_endedReview_returnsNull() {
            ReviewFinding finding = saveActiveFinding();
            Long answerId = messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.USER, "첫 답")).getId();
            finding.getReview().end();

            ReviewMessageResponse message = reviewWriter.saveAiMessage(finding.getId(), answerId, "후속 질문?");

            assertThat(message).isNull();
            assertThat(messageRepository.countByFindingIdAndRole(finding.getId(), ReviewMessageRole.AI)).isZero();
        }

        @Test
        @DisplayName("다른 검토의 카드면 FINDING_NOT_FOUND")
        void findingOfAnotherReview_throws() {
            ReviewFinding finding = saveActiveFinding();

            assertThatThrownBy(() -> reviewWriter.saveAnswer(userIdOf(finding), 9999L, finding.getId(), "답"))
                    .isInstanceOf(ReviewException.class)
                    .extracting("errorCode")
                    .isEqualTo(ReviewErrorCode.FINDING_NOT_FOUND);
        }

        @Test
        @DisplayName("종료된 검토면 REVIEW_NOT_FOUND")
        void endedReview_throws() {
            ReviewFinding finding = saveActiveFinding();
            ReflectionTestUtils.setField(finding.getReview(), "status", ReviewStatus.ENDED);
            em.flush();

            assertThatThrownBy(() -> reviewWriter.saveAnswer(userIdOf(finding), reviewIdOf(finding), finding.getId(), "답"))
                    .isInstanceOf(ReviewException.class)
                    .extracting("errorCode")
                    .isEqualTo(ReviewErrorCode.REVIEW_NOT_FOUND);
        }

        @Test
        @DisplayName("남의 검토면 FORBIDDEN_MEMO")
        void othersReview_throws() {
            ReviewFinding finding = saveActiveFinding();

            assertThatThrownBy(() -> reviewWriter.saveAnswer(userIdOf(finding) + 1, reviewIdOf(finding), finding.getId(), "답"))
                    .isInstanceOf(MemoException.class)
                    .extracting("errorCode")
                    .isEqualTo(MemoErrorCode.FORBIDDEN_MEMO);
        }

        @Test
        @DisplayName("메모가 휴지통에 있으면 MEMO_NOT_FOUND")
        void trashedMemo_throws() {
            ReviewFinding finding = saveActiveFinding();
            Long userId = userIdOf(finding);
            Long reviewId = reviewIdOf(finding);
            memoRepository.moveToTrash(finding.getReview().getMemo().getId(), LocalDateTime.now());

            assertThatThrownBy(() -> reviewWriter.saveAnswer(userId, reviewId, finding.getId(), "답"))
                    .isInstanceOf(MemoException.class)
                    .extracting("errorCode")
                    .isEqualTo(MemoErrorCode.MEMO_NOT_FOUND);
        }

        @Test
        @DisplayName("이미 반영한 카드면 FINDING_ALREADY_APPLIED")
        void appliedFinding_throws() {
            ReviewFinding finding = saveActiveFinding();
            ReflectionTestUtils.setField(finding, "status", FindingStatus.APPLIED);
            em.flush();

            assertThatThrownBy(() -> reviewWriter.saveAnswer(userIdOf(finding), reviewIdOf(finding), finding.getId(), "답"))
                    .isInstanceOf(ReviewException.class)
                    .extracting("errorCode")
                    .isEqualTo(ReviewErrorCode.FINDING_ALREADY_APPLIED);
        }
    }

    @Nested
    @DisplayName("다듬기 재료 준비")
    class PrepareRefine {

        @Autowired
        private ReviewMessageRepository messageRepository;

        @Test
        @DisplayName("답을 질문별로 묶는다: 후속 질문 전의 답은 첫 질문에, 후의 답은 후속 질문에")
        void groupsAnswersByQuestion() {
            ReviewFinding finding = saveActiveFinding();
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.USER, "음 1~2학년이 많이 사서"));
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.AI, "그 기준으로 보면 어떤 위치에 있나요?"));
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.USER, "3~4학년도 살 수는 있음"));
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.USER, "홍보는 저학년 위주로 할 듯"));

            RefineInput input = reviewWriter.prepareRefine(userIdOf(finding), reviewIdOf(finding), finding.getId());

            assertThat(input.anchorText()).isEqualTo("전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.");
            assertThat(input.questionAnswers()).containsExactly(
                    new QuestionAnswers("질문", List.of("음 1~2학년이 많이 사서")),
                    new QuestionAnswers("그 기준으로 보면 어떤 위치에 있나요?",
                            List.of("3~4학년도 살 수는 있음", "홍보는 저학년 위주로 할 듯"))
            );
            assertThat(input.rawText()).isEqualTo("음 1~2학년이 많이 사서\n3~4학년도 살 수는 있음\n홍보는 저학년 위주로 할 듯");
        }

        @Test
        @DisplayName("답하지 않은 후속 질문은 빼고 묶는다")
        void skipsUnansweredQuestion() {
            ReviewFinding finding = saveActiveFinding();
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.USER, "첫 답"));
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.AI, "후속 질문?"));

            RefineInput input = reviewWriter.prepareRefine(userIdOf(finding), reviewIdOf(finding), finding.getId());

            assertThat(input.questionAnswers()).containsExactly(new QuestionAnswers("질문", List.of("첫 답")));
        }

        @Test
        @DisplayName("AI의 마무리 말은 질문이 아니므로, 그 뒤에 덧붙인 답은 직전 질문에 묶는다")
        void closingMessageIsNotQuestion() {
            ReviewFinding finding = saveActiveFinding();
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.USER, "첫 답"));
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.AI, "그런 기준이군요."));
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.USER, "덧붙인 답"));

            RefineInput input = reviewWriter.prepareRefine(userIdOf(finding), reviewIdOf(finding), finding.getId());

            assertThat(input.questionAnswers()).containsExactly(new QuestionAnswers("질문", List.of("첫 답", "덧붙인 답")));
        }

        @Test
        @DisplayName("답이 하나도 없으면 ANSWER_REQUIRED")
        void noAnswers_throws() {
            ReviewFinding finding = saveActiveFinding();

            assertThatThrownBy(() -> reviewWriter.prepareRefine(userIdOf(finding), reviewIdOf(finding), finding.getId()))
                    .isInstanceOf(ReviewException.class)
                    .extracting("errorCode")
                    .isEqualTo(ReviewErrorCode.ANSWER_REQUIRED);
        }
    }

    @Nested
    @DisplayName("문서에 반영")
    class Apply {

        private static final String ANCHOR = "전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.";
        private static final String CONTENT = "2. 타깃\n" + ANCHOR + "\n판매자는 졸업 예정자와 3~4학년이다.";

        @Autowired
        private ReviewMessageRepository messageRepository;
        @Autowired
        private ApplicationEvents events;

        @Test
        @DisplayName("다듬은 문장의 첫 줄로 짚은 문장을 바꾸고 나머지는 그 아래에 넣고, 카드를 반영됨으로 바꾸고, 재임베딩 이벤트를 낸다")
        void refined_replacesAnchorAndMarksApplied() {
            ReviewFinding finding = saveFindingInMemo(CONTENT);
            answer(finding);
            String refined = "기초 전공책이 필요한 1~2학년을 주 사용자로 한다.\n선정 기준: 1~2학년이 많이 사기 때문이다.";

            ApplyResponse response = reviewWriter.apply(userIdOf(finding), reviewIdOf(finding), finding.getId(),
                    ApplyType.REFINED, refined);

            String expected = "2. 타깃\n" + refined + "\n판매자는 졸업 예정자와 3~4학년이다.";
            assertThat(response.content()).isEqualTo(expected);
            assertThat(memoRepository.findById(response.memoId()).orElseThrow().getContent()).isEqualTo(expected);
            assertThat(response.finding().status()).isEqualTo(FindingStatus.APPLIED);
            assertThat(response.finding().appliedText()).isEqualTo(refined);
            assertThat(findingRepository.findById(finding.getId()).orElseThrow().isApplied()).isTrue();
            assertThat(events.stream(MemoTextUpdatedEvent.class))
                    .containsExactly(new MemoTextUpdatedEvent(response.memoId(), userIdOf(finding)));
        }

        @Test
        @DisplayName("원문 그대로 넣기는 보낸 text와 상관없이 저장된 내 답을 순서대로 이어 넣는다")
        void raw_insertsStoredAnswers() {
            ReviewFinding finding = saveFindingInMemo(CONTENT);
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.USER, "음 1~2학년이 많이 사서"));
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.AI, "후속 질문?"));
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.USER, "홍보는 저학년 위주"));

            ApplyResponse response = reviewWriter.apply(userIdOf(finding), reviewIdOf(finding), finding.getId(),
                    ApplyType.RAW, "무시되는 문장");

            assertThat(response.finding().appliedText()).isEqualTo("음 1~2학년이 많이 사서\n홍보는 저학년 위주");
            assertThat(response.content()).contains(ANCHOR + "\n음 1~2학년이 많이 사서\n홍보는 저학년 위주\n");
        }

        @Test
        @DisplayName("원문 그대로 넣기인데 답이 없으면 ANSWER_REQUIRED")
        void rawWithoutAnswers_throws() {
            ReviewFinding finding = saveFindingInMemo(CONTENT);

            assertThatThrownBy(() -> reviewWriter.apply(userIdOf(finding), reviewIdOf(finding), finding.getId(), ApplyType.RAW, null))
                    .isInstanceOf(ReviewException.class)
                    .extracting("errorCode")
                    .isEqualTo(ReviewErrorCode.ANSWER_REQUIRED);
        }

        @Test
        @DisplayName("같은 문장이 다른 장에도 있으면 카드의 소제목(2. 타깃) 아래 문장을 바꾼다")
        void duplicatedSentence_replacesInFindingSection() {
            String content = "1. 배경\n" + ANCHOR + "\n2. 타깃\n" + ANCHOR + "\n판매자는 졸업 예정자와 3~4학년이다.";
            ReviewFinding finding = saveFindingInMemo(content);
            answer(finding);

            ApplyResponse response = reviewWriter.apply(userIdOf(finding), reviewIdOf(finding), finding.getId(),
                    ApplyType.REFINED, "고친 문장\n추가 문장");

            assertThat(response.content()).isEqualTo(
                    "1. 배경\n" + ANCHOR + "\n2. 타깃\n고친 문장\n추가 문장\n판매자는 졸업 예정자와 3~4학년이다.");
        }

        @Test
        @DisplayName("다듬은 문장 반영이어도 답이 없으면 ANSWER_REQUIRED이고 본문은 그대로다")
        void refinedWithoutAnswers_throws() {
            ReviewFinding finding = saveFindingInMemo(CONTENT);

            assertThatThrownBy(() -> reviewWriter.apply(userIdOf(finding), reviewIdOf(finding), finding.getId(),
                    ApplyType.REFINED, "답 없이 보낸 문장"))
                    .isInstanceOf(ReviewException.class)
                    .extracting("errorCode")
                    .isEqualTo(ReviewErrorCode.ANSWER_REQUIRED);
            assertThat(memoRepository.findById(finding.getReview().getMemo().getId()).orElseThrow().getContent())
                    .isEqualTo(CONTENT);
            assertThat(events.stream(MemoTextUpdatedEvent.class)).isEmpty();
        }

        @Test
        @DisplayName("본문이 바뀌어 짚은 문장을 못 찾으면 ANCHOR_NOT_FOUND이고 반영하지 않는다")
        void anchorMissing_throws() {
            ReviewFinding finding = saveFindingInMemo("2. 타깃\n누군가 고쳐 쓴 문장.");
            answer(finding);

            assertThatThrownBy(() -> reviewWriter.apply(userIdOf(finding), reviewIdOf(finding), finding.getId(), ApplyType.REFINED, "문장"))
                    .isInstanceOf(ReviewException.class)
                    .extracting("errorCode")
                    .isEqualTo(ReviewErrorCode.ANCHOR_NOT_FOUND);
            assertThat(finding.isApplied()).isFalse();
            assertThat(events.stream(MemoTextUpdatedEvent.class)).isEmpty();
        }

        @Test
        @DisplayName("이미 반영한 카드면 FINDING_ALREADY_APPLIED(두 번 눌러도 한 번만 들어감)")
        void appliedTwice_throws() {
            ReviewFinding finding = saveFindingInMemo(CONTENT);
            answer(finding);
            reviewWriter.apply(userIdOf(finding), reviewIdOf(finding), finding.getId(), ApplyType.REFINED, "문장");

            assertThatThrownBy(() -> reviewWriter.apply(userIdOf(finding), reviewIdOf(finding), finding.getId(), ApplyType.REFINED, "문장"))
                    .isInstanceOf(ReviewException.class)
                    .extracting("errorCode")
                    .isEqualTo(ReviewErrorCode.FINDING_ALREADY_APPLIED);
        }

        @Test
        void undoPreservesAnswersAndOtherEdits() {
            ReviewFinding finding = saveFindingInMemo(CONTENT);
            answer(finding);
            Long userId = userIdOf(finding);
            Long reviewId = reviewIdOf(finding);
            ApplyResponse applied = reviewWriter.apply(userId, reviewId, finding.getId(), ApplyType.REFINED, "첫 줄\n둘째 줄");
            assertThat(applied.aiMessage().content()).startsWith("본문에 넣었어요.");
            Memo memo = finding.getReview().getMemo();
            memo.update(memo.getTitle(), applied.content() + "\n직접 추가");
            ApplyResponse undone = reviewWriter.undo(userId, reviewId, finding.getId());
            assertThat(undone.content()).isEqualTo(CONTENT + "\n직접 추가");
            assertThat(undone.finding().status()).isEqualTo(FindingStatus.ANSWERING);
            assertThat(undone.finding().appliedText()).isNull();
            assertThat(undone.aiMessage()).isNull();
            assertThat(events.stream(MemoTextUpdatedEvent.class)).hasSize(2);
            assertThat(reviewWriter.prepareRefine(userId, reviewId, finding.getId()).rawText()).isEqualTo("내 답");
            assertThatThrownBy(() -> reviewWriter.undo(userId, reviewId, finding.getId()))
                    .extracting("errorCode").isEqualTo(ReviewErrorCode.UNDO_CONFLICT);
        }

        @Test
        @DisplayName("예전에 짚은 문장 아래에 넣기만 한 카드(replacedText 없음)도 되돌린다")
        void undoLegacyInsertedCard() {
            String inserted = "선정 기준: 많이 사기 때문이다.";
            ReviewFinding finding = saveFindingInMemo(CONTENT.replace(ANCHOR, ANCHOR + "\n" + inserted));
            answer(finding);
            finding.apply(inserted);

            assertThat(reviewWriter.undo(userIdOf(finding), reviewIdOf(finding), finding.getId()).content()).isEqualTo(CONTENT);
        }

        @Test
        @DisplayName("다듬은 문장으로 바꾼 뒤 그 문장을 고쳤으면 되돌리지 않는다")
        void undoRejectsEditedReplacement() {
            ReviewFinding finding = saveFindingInMemo(CONTENT);
            answer(finding);
            ApplyResponse applied = reviewWriter.apply(userIdOf(finding), reviewIdOf(finding), finding.getId(),
                    ApplyType.REFINED, "고친 문장이다.\n이유: 많이 산다.");
            Memo memo = finding.getReview().getMemo();
            memo.update(memo.getTitle(), applied.content().replace("고친 문장이다.", "또 고친 말이다."));

            assertThatThrownBy(() -> reviewWriter.undo(userIdOf(finding), reviewIdOf(finding), finding.getId()))
                    .extracting("errorCode").isEqualTo(ReviewErrorCode.UNDO_CONFLICT);
            assertThat(finding.isApplied()).isTrue();
        }

        @Test
        void undoRejectsEditedLine() {
            ReviewFinding finding = saveFindingInMemo(CONTENT);
            answer(finding);
            ApplyResponse applied = reviewWriter.apply(userIdOf(finding), reviewIdOf(finding), finding.getId(), ApplyType.RAW, null);
            Memo memo = finding.getReview().getMemo();
            memo.update(memo.getTitle(), applied.content().replace("내 답", "내 답 수정"));
            assertThatThrownBy(() -> reviewWriter.undo(userIdOf(finding), reviewIdOf(finding), finding.getId()))
                    .extracting("errorCode").isEqualTo(ReviewErrorCode.UNDO_CONFLICT);
            assertThat(memo.getContent()).contains("내 답 수정");
            assertThat(finding.isApplied()).isTrue();
        }

        private void answer(ReviewFinding finding) {
            messageRepository.save(ReviewMessage.of(finding, ReviewMessageRole.USER, "내 답"));
        }

        private ReviewFinding saveFindingInMemo(String content) {
            User user = userRepository.save(User.createSocialUser("test@test.com", "테스터", null, "google"));
            Memo memo = memoRepository.save(Memo.createMemo("전공책 중고거래 기획서", content, user));
            Review review = reviewRepository.save(Review.start(memo, 2, content));
            return findingRepository.save(ReviewFinding.create(review, 1, "판단 기준", "2. 타깃",
                    ANCHOR, "제목", "짚은 곳", "근거", "질문"));
        }
    }

    @Nested
    @DisplayName("다시 검토")
    class Rerun {

        private static final String A = "전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.";
        private static final String B = "판매자는 졸업 예정자와 3~4학년이다.";
        private static final String D = "거래는 학생회관 사물함을 통한 비대면 방식으로 진행한다.";
        private static final String C = "학생회가 사물함 관리를 맡는다.";
        private static final String CONTENT = String.join("\n",
                "2. 타깃", A, "선정 기준: 많이 사기 때문이다.", B, D, C);

        @Autowired
        private ReviewMessageRepository messageRepository;

        private Review oldReview;
        private ReviewFinding findingB;

        // v2: A는 반영함, B는 답하는 중(대화 2개), C는 아직 안 건드림
        private void givenVersionTwo() {
            User user = userRepository.save(User.createSocialUser("test@test.com", "테스터", null, "google"));
            Memo memo = memoRepository.save(Memo.createMemo("전공책 중고거래 기획서", CONTENT, user));
            oldReview = reviewRepository.save(Review.start(memo, 2, "v2 때 본문"));

            ReviewFinding findingA = finding(oldReview, 1, A);
            findingA.apply("선정 기준: 많이 사기 때문이다.");
            findingB = finding(oldReview, 2, B);
            findingB.markAnswering();
            findingRepository.saveAll(List.of(findingA, findingB, finding(oldReview, 3, C)));
            messageRepository.save(ReviewMessage.of(findingB, ReviewMessageRole.USER, "책이 남는 학년이라서"));
            messageRepository.save(ReviewMessage.of(findingB, ReviewMessageRole.AI, "그럼 2학년은 어떤가요?"));
        }

        @Test
        @DisplayName("준비: 현재 본문과, 반영하지 않은 카드의 문장만 '이미 짚은 문장'으로 돌려준다")
        void prepare_returnsUnappliedAnchors() {
            givenVersionTwo();

            RerunInput input = reviewWriter.prepareRerun(userIdOf(findingB), oldReview.getId());

            assertThat(input.content()).isEqualTo(CONTENT);
            assertThat(input.title()).isEqualTo("전공책 중고거래 기획서");
            assertThat(input.excludedAnchors()).containsExactly(B, C);
            assertThat(input.resolvedGaps()).containsExactly(new ResolvedGap("제목 1", A, "선정 기준: 많이 사기 때문이다."));
        }

        @Test
        @DisplayName("준비: 이전 버전에서 반영한 빈틈도 '이미 반영한 빈틈'으로 함께 돌려준다")
        void prepare_includesGapsAppliedInEarlierVersions() {
            givenVersionTwo();
            Memo memo = oldReview.getMemo();
            oldReview.end();
            Review v3 = reviewRepository.save(Review.start(memo, 3, CONTENT));
            ReviewFinding appliedInV3 = finding(v3, 1, D);
            appliedInV3.apply("방식 기준: 시간을 맞추기 어렵다.");
            findingRepository.saveAll(List.of(appliedInV3, finding(v3, 2, C)));

            RerunInput input = reviewWriter.prepareRerun(userIdOf(findingB), v3.getId());

            assertThat(input.excludedAnchors()).containsExactly(C);
            assertThat(input.resolvedGaps()).containsExactly(
                    new ResolvedGap("제목 1", A, "선정 기준: 많이 사기 때문이다."),
                    new ResolvedGap("제목 1", D, "방식 기준: 시간을 맞추기 어렵다."));
        }

        @Test
        @DisplayName("저장: 이전 버전은 종료로 남기고, 반영 안 한 카드는 대화째 복사, 새 빈틈은 추가, 본문 순서로 번호를 다시 매긴다")
        void save_createsNextVersion() {
            givenVersionTwo();

            ReviewResponse response = reviewWriter.saveRerun(memoIdOf(oldReview), 0L, oldReview.getId(), CONTENT,
                    List.of(draft(D), draft(B)), 10);

            assertThat(response.version()).isEqualTo(3);
            assertThat(response.reviewId()).isNotEqualTo(oldReview.getId());
            assertThat(response.findings()).extracting(FindingResponse::anchorText).containsExactly(B, D, C);
            assertThat(response.findings()).extracting(FindingResponse::number).containsExactly(1, 2, 3);

            FindingResponse copiedB = response.findings().get(0);
            assertThat(copiedB.findingId()).isNotEqualTo(findingB.getId());
            assertThat(copiedB.status()).isEqualTo(FindingStatus.ANSWERING);
            assertThat(copiedB.messages()).extracting(ReviewMessageResponse::content)
                    .containsExactly("책이 남는 학년이라서", "그럼 2학년은 어떤가요?");
            assertThat(response.findings().get(1).status()).isEqualTo(FindingStatus.OPEN);

            Review saved = reviewRepository.findById(response.reviewId()).orElseThrow();
            assertThat(saved.isActive()).isTrue();
            assertThat(saved.getContentSnapshot()).isEqualTo(CONTENT);
            assertThat(oldReview.getStatus()).isEqualTo(ReviewStatus.ENDED);
            // 이전 버전 기록은 그대로
            assertThat(findingRepository.findByReviewIdOrderByNumberAsc(oldReview.getId())).hasSize(3);
            assertThat(messageRepository.countByFindingIdAndRole(findingB.getId(), ReviewMessageRole.USER)).isEqualTo(1);
        }

        @Test
        @DisplayName("저장: 남은 카드와 새 빈틈을 합쳐 최대 개수를 넘지 않는다(남은 카드가 우선)")
        void save_respectsMaxFindings() {
            givenVersionTwo();

            ReviewResponse response = reviewWriter.saveRerun(memoIdOf(oldReview), 0L, oldReview.getId(), CONTENT, List.of(draft(D)), 2);

            assertThat(response.findings()).extracting(FindingResponse::anchorText).containsExactly(B, C);
        }

        @Test
        @DisplayName("이미 종료된 검토면 REVIEW_NOT_FOUND")
        void endedReview_throws() {
            givenVersionTwo();
            oldReview.end();

            assertThatThrownBy(() -> reviewWriter.saveRerun(memoIdOf(oldReview), 0L, oldReview.getId(), CONTENT, List.of(), 10))
                    .isInstanceOf(ReviewException.class)
                    .extracting("errorCode")
                    .isEqualTo(ReviewErrorCode.REVIEW_NOT_FOUND);
            assertThatThrownBy(() -> reviewWriter.prepareRerun(userIdOf(findingB), oldReview.getId()))
                    .isInstanceOf(ReviewException.class)
                    .extracting("errorCode")
                    .isEqualTo(ReviewErrorCode.REVIEW_NOT_FOUND);
        }

        @Test
        @DisplayName("분석하는 사이 메모가 휴지통으로 갔으면 MEMO_IN_TRASH이고 이전 버전은 진행 중으로 남는다")
        void trashedWhileAnalyzing_throws() {
            givenVersionTwo();
            Long memoId = memoIdOf(oldReview);
            memoRepository.moveToTrash(memoId, LocalDateTime.now());

            assertThatThrownBy(() -> reviewWriter.saveRerun(memoId, 0L, oldReview.getId(), CONTENT, List.of(draft(D)), 10))
                    .isInstanceOf(ReviewException.class)
                    .extracting("errorCode")
                    .isEqualTo(ReviewErrorCode.MEMO_IN_TRASH);
            assertThat(reviewRepository.findById(oldReview.getId()).orElseThrow().isActive()).isTrue();
            assertThat(reviewRepository.findLatestVersion(memoId)).contains(2);
        }

        private ReviewFinding finding(Review review, int number, String anchor) {
            return ReviewFinding.create(review, number, "판단 기준", "2. 타깃",
                    anchor, "제목 " + number, "짚은 곳", "근거", "질문");
        }
    }

    private ReviewFinding saveActiveFinding() {
        Review review = reviewRepository.save(Review.start(saveMemo(), 2, "본문"));
        return findingRepository.save(ReviewFinding.create(review, 1, "판단 기준", "2. 타깃",
                "전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.", "제목", "짚은 곳", "근거", "질문"));
    }

    private Long userIdOf(ReviewFinding finding) {
        return finding.getReview().getMemo().getUser().getId();
    }

    private Long memoIdOf(Review review) {
        return review.getMemo().getId();
    }

    private Long reviewIdOf(ReviewFinding finding) {
        return finding.getReview().getId();
    }

    private Memo saveMemo() {
        User user = userRepository.save(User.createSocialUser("test@test.com", "테스터", null, "google"));
        return memoRepository.save(Memo.createMemo("제목", "본문", user));
    }

    private ValidFindingDraft draft(String anchorText) {
        return new ValidFindingDraft("판단 기준", "2. 타깃", anchorText,
                "제목", "짚은 곳", "근거", "질문");
    }
}
