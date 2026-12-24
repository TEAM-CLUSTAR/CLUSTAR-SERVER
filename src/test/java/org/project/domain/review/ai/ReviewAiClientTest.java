package org.project.domain.review.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.project.domain.review.ai.dto.ResolvedGap;
import org.project.domain.review.ai.dto.AnalysisResult;
import org.project.domain.review.ai.dto.DialogueLine;
import org.project.domain.review.ai.dto.FollowUpAction;
import org.project.domain.review.ai.dto.FollowUpInput;
import org.project.domain.review.ai.dto.FollowUpResult;
import org.project.domain.review.ai.dto.QuestionAnswers;
import org.project.domain.review.ai.dto.RefineInput;
import org.project.domain.review.config.ReviewProperties;
import org.project.domain.review.entity.ReviewMessageRole;
import org.project.global.exception.domainException.ReviewException;
import org.project.global.exception.errorcode.ReviewErrorCode;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.retry.annotation.EnableRetry;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@DisplayName("ReviewAiClient 분석 호출 테스트")
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = ReviewAiClientTest.TestConfig.class)
class ReviewAiClientTest {

    private static final String ASK_JSON = """
            {"analysis":"기준에 맞지 않는 학생은 말하지 않았다.","decision":"ASK_FOLLOWUP",
            "message":"많이 산다고 보셨군요. 기준에 맞지 않는 학생은 어떤 위치에 있나요?"}""";
    private static final String CLOSE_JSON = """
            {"analysis":"고른 이유를 설명했다.","decision":"CLOSE_SUMMARY","message":"기초 전공책을 많이 사는 학년을 고르신 기준이군요."}""";

    private static final String VALID_JSON = """
            {"findings":[{"category":"판단 기준","sectionLabel":"2. 타깃",
            "anchorText":"전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.",
            "title":"타깃 학년을 고른 기준이 없어요","reason":"짚은 곳","evidence":"근거",
            "question":"여러 학년 중 1~2학년을 주 사용자로 고른 기준은 무엇인가요?"}]}
            """;

    @Autowired
    private ReviewAiClient reviewAiClient;
    @Autowired
    private ScriptedChatModel chatModel;
    @Autowired
    private ReviewAiCallLogWriter logWriter;

    @BeforeEach
    void setUp() {
        chatModel.reset();
        clearInvocations(logWriter);
    }

    @Test
    @DisplayName("AI가 준 JSON을 빈틈 목록으로 바꾸고, 제목·본문과 분석 설정을 담아 호출한다")
    void analyze_parsesJsonAndSendsDocument() {
        chatModel.respond(VALID_JSON);

        AnalysisResult result = reviewAiClient.analyze(3L, "전공책 중고거래 기획서", "본문 내용", List.of(), List.of());

        assertThat(result.findings()).hasSize(1);
        assertThat(result.findings().get(0).category()).isEqualTo("판단 기준");
        assertThat(result.findings().get(0).anchorText()).isEqualTo("전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.");

        Prompt prompt = chatModel.lastPrompt();
        assertThat(prompt.getContents()).contains("전공책 중고거래 기획서", "본문 내용");
        GoogleGenAiChatOptions options = (GoogleGenAiChatOptions) prompt.getOptions();
        assertThat(options.getModel()).isEqualTo("test-model");
        assertThat(options.getTemperature()).isEqualTo(0.2);
        assertThat(options.getResponseMimeType()).isEqualTo("application/json");
        verify(logWriter).success(any(), any(), anyLong());
    }

    @Test
    @DisplayName("글의 목적(documentGoal)을 먼저 쓰게 하고, 함께 와도 빈틈 목록을 읽는다")
    void analyze_readsDocumentGoalWithFindings() {
        chatModel.respond(VALID_JSON.replaceFirst("\\{", "{\"documentGoal\":\"버려지는 전공책을 싸게 다시 쓰게 한다\","));

        AnalysisResult result = reviewAiClient.analyze(3L, "제목", "본문", List.of(), List.of());

        assertThat(result.documentGoal()).isEqualTo("버려지는 전공책을 싸게 다시 쓰게 한다");
        assertThat(result.findings()).hasSize(1);
        assertThat(chatModel.lastPrompt().getContents()).contains("documentGoal");
    }

    @Test
    @DisplayName("분석 호출은 한글 유형을 자유롭게 생성하는 응답 스키마를 함께 보내고, Gemini 스키마로 읽힌다")
    void analyze_sendsSchemaWithoutCategoryEnum() {
        chatModel.respond(VALID_JSON);

        reviewAiClient.analyze(3L, "제목", "본문", List.of(), List.of());

        String schema = ((GoogleGenAiChatOptions) chatModel.lastPrompt().getOptions()).getResponseSchema();
        assertThat(schema).contains("한글 유형명").doesNotContain("$schema", "\"enum\"");
        // 필드별 규칙이 스키마 설명으로 실린다
        assertThat(schema).contains("'~습니다'는 쓰지 않는다", "해결책, 선택지, 자료 조사 요구 금지");
        assertThat(com.google.genai.types.Schema.fromJson(schema).properties()).isPresent();
    }

    @Test
    @DisplayName("답변 판정은 네 가지 행동만 고르게 하는 응답 스키마를 보내고, Gemini 스키마로 읽힌다")
    void followUp_sendsSchemaWithDecisionEnum() {
        chatModel.respond(ASK_JSON);

        reviewAiClient.followUp(followUpInput(true));

        String schema = ((GoogleGenAiChatOptions) chatModel.lastPrompt().getOptions()).getResponseSchema();
        assertThat(schema).contains("ASK_FOLLOWUP", "CLOSE_SUMMARY", "CLOSE_GENTLY", "REDIRECT").doesNotContain("$schema");
        assertThat(com.google.genai.types.Schema.fromJson(schema).properties()).isPresent();
    }

    @Test
    @DisplayName("첫 응답이 JSON이 아니면 다시 요청해서 성공한다")
    void analyze_retriesOnBrokenJson() {
        chatModel.respond("JSON이 아닌 응답");
        chatModel.respond(VALID_JSON);

        AnalysisResult result = reviewAiClient.analyze(3L, "제목", "본문", List.of(), List.of());

        assertThat(result.findings()).hasSize(1);
        assertThat(chatModel.callCount()).isEqualTo(2);
        verify(logWriter, times(1)).failure(any(), any(), any());
        verify(logWriter, times(1)).success(any(), any(), anyLong());
    }

    @Test
    @DisplayName("3번 모두 실패하면 REVIEW_AI_FAILED")
    void analyze_failsAfterMaxAttempts() {
        chatModel.fail();
        chatModel.fail();
        chatModel.fail();

        assertThatThrownBy(() -> reviewAiClient.analyze(3L, "제목", "본문", List.of(), List.of()))
                .isInstanceOf(ReviewException.class)
                .extracting("errorCode")
                .isEqualTo(ReviewErrorCode.REVIEW_AI_FAILED);
        assertThat(chatModel.callCount()).isEqualTo(3);
        verify(logWriter, times(3)).failure(any(), isNull(), any());
    }

    @Test
    @DisplayName("다시 검토: 이미 짚은 문장 목록을 '다시 짚지 말 것'으로 함께 보낸다")
    void analyze_sendsAlreadyFoundAnchors() {
        chatModel.respond("{\"findings\":[]}");

        reviewAiClient.analyze(3L, "제목", "본문", List.of("학생회가 사물함 관리를 맡는다."), List.of());

        assertThat(chatModel.lastPrompt().getContents()).contains("[이미 짚은 문장]", "- 학생회가 사물함 관리를 맡는다.");
    }

    @Test
    @DisplayName("처음 검토는 '이미 짚은 문장' 칸을 넣지 않는다")
    void analyze_firstReviewHasNoAlreadyFoundSection() {
        chatModel.respond("{\"findings\":[]}");

        reviewAiClient.analyze(3L, "제목", "본문", List.of(), List.of());

        assertThat(chatModel.lastPrompt().getContents()).doesNotContain("[이미 짚은 문장]", "[이미 반영한 빈틈]");
    }

    @Test
    @DisplayName("다시 검토: 이미 반영한 빈틈(제목·짚은 문장·넣은 문장)을 보내, 해결됐으면 같은 빈틈을 다시 내지 않도록 알린다")
    void analyze_sendsResolvedGaps() {
        chatModel.respond("{\"findings\":[]}");

        reviewAiClient.analyze(3L, "제목", "본문", List.of(), List.of(new ResolvedGap(
                "회비 미납 시 처리 방안이 없어요", "회비는 MT 일주일 전까지 총무 계좌로 받는다.", "미납자는 MT에 참가할 수 없다.")));

        assertThat(chatModel.lastPrompt().getContents()).contains(
                "[이미 반영한 빈틈]",
                "회비 미납 시 처리 방안이 없어요",
                "회비는 MT 일주일 전까지 총무 계좌로 받는다.",
                "미납자는 MT에 참가할 수 없다.",
                "해결했으면 같은 빈틈을 다시 내지 않는다");
    }

    @Test
    @DisplayName("답변 판정: 첫 질문부터 마지막 답까지 대화를 담아 호출하고 판정과 할 말을 돌려준다")
    void followUp_returnsDecisionAndMessage() {
        chatModel.respond(ASK_JSON);

        FollowUpResult result = reviewAiClient.followUp(followUpInput(true));

        assertThat(result.decision()).isEqualTo(FollowUpAction.ASK_FOLLOWUP);
        assertThat(result.message()).isEqualTo("많이 산다고 보셨군요. 기준에 맞지 않는 학생은 어떤 위치에 있나요?");
        Prompt prompt = chatModel.lastPrompt();
        assertThat(prompt.getContents()).contains(
                "도우미: 여러 학년 중 1~2학년을 주 사용자로 고른 기준은 무엇인가요?",
                "사용자: 음 1~2학년이 기초 전공책을 제일 많이 사서");
        assertThat(prompt.getContents()).doesNotContain("[더 묻지 않는다]");
        assertThat(((GoogleGenAiChatOptions) prompt.getOptions()).getTemperature()).isEqualTo(0.3);
    }

    @Test
    @DisplayName("답변 판정: 마무리하는 말에 질문이 섞이면 버리고 다시 요청한다")
    void followUp_retriesWhenClosingAsks() {
        chatModel.respond("{\"analysis\":\"충분함\",\"decision\":\"CLOSE_SUMMARY\",\"message\":\"저학년 위주군요. 홍보는 어떻게 하나요?\"}");
        chatModel.respond(CLOSE_JSON);

        FollowUpResult result = reviewAiClient.followUp(followUpInput(true));

        assertThat(result.decision()).isEqualTo(FollowUpAction.CLOSE_SUMMARY);
        assertThat(result.message()).isEqualTo("기초 전공책을 많이 사는 학년을 고르신 기준이군요.");
        assertThat(chatModel.callCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("답변 판정: 더 물을 수 없으면 그렇게 알리고, 그래도 질문이 오면 버린다")
    void followUp_rejectsQuestionWhenCannotAsk() {
        chatModel.respond(ASK_JSON);
        chatModel.respond(CLOSE_JSON);

        FollowUpResult result = reviewAiClient.followUp(followUpInput(false));

        assertThat(result.decision()).isEqualTo(FollowUpAction.CLOSE_SUMMARY);
        assertThat(chatModel.lastPrompt().getContents()).contains("[더 묻지 않는다]");
        assertThat(chatModel.callCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("답변 판정: 할 말이 비어 있거나 계속 실패하면 3번 시도 후 REVIEW_AI_FAILED")
    void followUp_failsAfterMaxAttempts() {
        chatModel.respond("{\"analysis\":\"\",\"decision\":\"ASK_FOLLOWUP\",\"message\":\"  \"}");

        assertThatThrownBy(() -> reviewAiClient.followUp(followUpInput(true)))
                .isInstanceOf(ReviewException.class)
                .extracting("errorCode")
                .isEqualTo(ReviewErrorCode.REVIEW_AI_FAILED);
        assertThat(chatModel.callCount()).isEqualTo(3);
    }

    private static final String TARGET = "전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.";
    private static final String FEE = "수수료는 받지 않고 학생회 예산으로 운영한다.";

    private String refineJson(boolean hasContent, String replacement, String supplements) {
        return "{\"analysis\":\"생각\",\"hasContent\":%s,\"replacement\":\"%s\",\"supplements\":[%s]}"
                .formatted(hasContent, replacement, supplements);
    }

    private String supplement(String label, String sentence) {
        return "{\"label\":\"%s\",\"sentence\":\"%s\"}".formatted(label, sentence);
    }

    @Test
    @DisplayName("다듬기: 첫 줄은 짚은 문장을 대신할 문장, 그 아래는 '항목: 내용' 줄이고, 본문·질문·답을 담아 호출한다")
    void refine_replacementThenSupplements() {
        chatModel.respond(refineJson(true, "기초 전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.",
                supplement("그 외 학생", "3~4학년도 살 수 있지만, 홍보는 저학년 위주로 한다.")));

        String refined = reviewAiClient.refine(refineInput());

        assertThat(refined).isEqualTo("기초 전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.\n"
                + "그 외 학생: 3~4학년도 살 수 있지만, 홍보는 저학년 위주로 한다.");
        Prompt prompt = chatModel.lastPrompt();
        assertThat(prompt.getContents()).contains("본문 전체", "음 1~2학년이 기초 전공책을 제일 많이 사서", "3~4학년도 살 수는 있는데 홍보는 저학년 위주로 할 듯");
        GoogleGenAiChatOptions options = (GoogleGenAiChatOptions) prompt.getOptions();
        assertThat(options.getTemperature()).isEqualTo(0.1);
        assertThat(options.getResponseSchema()).contains("hasContent", "replacement", "supplements");
    }

    @Test
    @DisplayName("다듬기: 문장부호나 띄어쓰기만 다르게 옮긴 원래 문장은 본문에 적힌 그대로 돌려놓는다")
    void refine_keepsOriginalSentence() {
        chatModel.respond(refineJson(true, "전공책이 필요한 1~2학년 재학생을  주 사용자로 한다",
                supplement("선정 기준", "기초 전공책을 제일 많이 산다.")));

        assertThat(reviewAiClient.refine(refineInput())).isEqualTo(TARGET + "\n선정 기준: 기초 전공책을 제일 많이 산다.");
    }

    @Test
    @DisplayName("다듬기: 숫자 사이의 기호만 바뀌어도(1~2 → 1.2) 고친 문장으로 본다")
    void refine_keepsNumberSymbolChange() {
        chatModel.respond(refineJson(true, TARGET.replace("1~2", "1.2"), ""));
        RefineInput input = refineInput();
        RefineInput answered = new RefineInput(input.memoId(), input.memoContent(), input.sectionLabel(), input.anchorText(),
                List.of(new QuestionAnswers("질문", List.of("1.2학년으로 할게"))));

        assertThat(reviewAiClient.refine(answered)).isEqualTo(TARGET.replace("1~2", "1.2"));
    }

    @Test
    @DisplayName("다듬기: 새로 붙인 목록 기호는 빼고, 여러 줄로 온 문장은 한 줄로 잇는다")
    void refine_removesListMarkerAndLineBreaks() {
        chatModel.respond(refineJson(true, "- 1~2학년 재학생을\\n주 사용자로 한다.", ""));

        assertThat(reviewAiClient.refine(refineInput())).isEqualTo("1~2학년 재학생을 주 사용자로 한다.");
    }

    @Test
    @DisplayName("다듬기: 문서에 넣을 내용이 없거나 원래 문장과 달라진 것이 없으면 빈 문자열이다(다시 요청하지 않음)")
    void refine_nothingToApply_empty() {
        chatModel.respond(refineJson(false, "", ""));
        chatModel.respond(refineJson(true, TARGET, ""));

        assertThat(reviewAiClient.refine(refineInput())).isEmpty();
        assertThat(reviewAiClient.refine(refineInput())).isEmpty();
        assertThat(chatModel.callCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("다듬기: 원래 문장과 대화에 없던 숫자가 나오면 버리고 다시 요청한다")
    void refine_retriesWhenNewNumberAppears() {
        chatModel.respond(refineJson(true, TARGET, supplement("선정 기준", "전체 구매의 70%를 차지한다.")));
        chatModel.respond(refineJson(true, TARGET, supplement("선정 기준", "기초 전공책을 제일 많이 산다.")));

        assertThat(reviewAiClient.refine(refineInput())).isEqualTo(TARGET + "\n선정 기준: 기초 전공책을 제일 많이 산다.");
        assertThat(chatModel.callCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("다듬기: 답의 숫자 일부만 떼어 쓴 숫자(1000 → 100, 15% → 5%)는 답에 없던 숫자로 보고 다시 요청한다")
    void refine_rejectsNumberThatIsOnlyPartOfAnswerNumber() {
        chatModel.respond(refineJson(true, FEE, supplement("예산", "예산은 100원이고 5%를 남긴다.")));
        chatModel.respond(refineJson(true, FEE, supplement("예산", "예산은 1000원이고 15%를 남긴다.")));

        assertThat(reviewAiClient.refine(singleAnswerInput("예산은 1000원, 15%는 남김")))
                .isEqualTo(FEE + "\n예산: 예산은 1000원이고 15%를 남긴다.");
        assertThat(chatModel.callCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("다듬기: 1,000과 1000처럼 쉼표만 다른 숫자는 같은 숫자로 본다")
    void refine_acceptsSameNumberWithoutComma() {
        chatModel.respond(refineJson(true, FEE, supplement("예산", "예산은 1000원이다.")));

        assertThat(reviewAiClient.refine(singleAnswerInput("예산은 1,000원"))).isEqualTo(FEE + "\n예산: 예산은 1000원이다.");
        assertThat(chatModel.callCount()).isEqualTo(1);
    }

    private RefineInput singleAnswerInput(String answer) {
        return new RefineInput(3L, "본문 전체", "4. 운영", "수수료는 받지 않고 학생회 예산으로 운영한다.", List.of(
                new QuestionAnswers("운영 비용은 어떻게 마련하나요?", List.of(answer))
        ));
    }

    private RefineInput refineInput() {
        return new RefineInput(3L, "본문 전체", "2. 타깃", "전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.", List.of(
                new QuestionAnswers("여러 학년 중 1~2학년을 주 사용자로 고른 기준은 무엇인가요?",
                        List.of("음 1~2학년이 기초 전공책을 제일 많이 사서")),
                new QuestionAnswers("그 기준으로 보면, 기준에 맞지 않는 학생은 어떤 위치에 있나요?",
                        List.of("3~4학년도 살 수는 있는데 홍보는 저학년 위주로 할 듯"))
        ));
    }

    private FollowUpInput followUpInput(boolean canAsk) {
        return new FollowUpInput(3L, 501L, "전공책 중고거래 기획서", "본문", "2. 타깃",
                "전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.",
                "짚은 곳", "근거",
                List.of(new DialogueLine(ReviewMessageRole.AI, "여러 학년 중 1~2학년을 주 사용자로 고른 기준은 무엇인가요?"),
                        new DialogueLine(ReviewMessageRole.USER, "음 1~2학년이 기초 전공책을 제일 많이 사서")),
                canAsk);
    }

    @TestConfiguration
    @EnableRetry
    @Import(ReviewAiClient.class)
    static class TestConfig {
        @Bean
        ScriptedChatModel chatModel() {
            return new ScriptedChatModel();
        }

        @Bean
        ReviewAiCallLogWriter logWriter() {
            return mock(ReviewAiCallLogWriter.class);
        }

        @Bean
        ReviewProperties reviewProperties() {
            ReviewProperties properties = new ReviewProperties();
            properties.setMinContentLength(300);
            properties.setMaxFindings(10);
            properties.getAi().setModel("test-model");
            properties.getAi().setAnalysisTemperature(0.2);
            properties.getAi().setQuestionTemperature(0.3);
            properties.getAi().setRefineTemperature(0.1);
            return properties;
        }
    }

    // 정해 둔 순서대로 응답하거나 실패하는 테스트용 모델
    static class ScriptedChatModel implements ChatModel {
        private final Deque<String> script = new ArrayDeque<>();
        private final AtomicInteger callCount = new AtomicInteger();
        private Prompt lastPrompt;

        @Override
        public ChatResponse call(Prompt prompt) {
            callCount.incrementAndGet();
            lastPrompt = prompt;
            String next = script.poll();
            if (next == null) {
                throw new RuntimeException("Gemini 503");
            }
            return new ChatResponse(List.of(new Generation(new AssistantMessage(next))));
        }

        void respond(String text) {
            script.add(text);
        }

        void fail() {
            // 큐가 비어 있으면 실패하므로 아무것도 넣지 않는다
        }

        void reset() {
            script.clear();
            callCount.set(0);
            lastPrompt = null;
        }

        int callCount() {
            return callCount.get();
        }

        Prompt lastPrompt() {
            return lastPrompt;
        }
    }
}
