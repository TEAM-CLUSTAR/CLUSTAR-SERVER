package org.project.domain.review.ai;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.project.domain.review.ai.dto.AnalysisResult;
import org.project.domain.review.ai.dto.DialogueLine;
import org.project.domain.review.ai.dto.FollowUpInput;
import org.project.domain.review.ai.dto.FollowUpResult;
import org.project.domain.review.ai.dto.QuestionAnswers;
import org.project.domain.review.ai.dto.RefineInput;
import org.project.domain.review.ai.dto.RefineResult;
import org.project.domain.review.ai.dto.ResolvedGap;
import org.project.domain.review.config.ReviewProperties;
import org.project.domain.review.entity.ReviewAiCallLog.ReviewAiCall;
import org.project.domain.review.entity.ReviewAiCallType;
import org.project.domain.review.entity.ReviewMessageRole;
import org.project.global.exception.domainException.ReviewException;
import org.project.global.exception.errorcode.ReviewErrorCode;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Recover;
import org.springframework.retry.annotation.Retryable;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

// 검토 전용 AI 호출.
// 공용 ChatClient 빈에는 대화 메모리(MessageChatMemoryAdvisor)가 붙어 있어 쓰지 않고 ChatModel을 직접 부른다.
// 검토는 필요한 맥락(본문, 카드, 답)을 매번 프롬프트에 직접 넣으므로 대화 메모리가 필요 없다
@Slf4j
@Component
@RequiredArgsConstructor
public class ReviewAiClient {

    private static final String JSON_MIME_TYPE = "application/json";
    // 1,000처럼 쉼표가 낀 숫자와 3.5 같은 소수를 한 덩어리로 본다
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:,\\d{3})*(?:\\.\\d+)?");
    private static final Pattern LIST_MARKER = Pattern.compile("^(?:[-*>•]|\\d+[.)])\\s+");

    private final ChatModel chatModel;
    private final ReviewProperties properties;
    private final ReviewAiCallLogWriter logWriter;

    private final BeanOutputConverter<AnalysisResult> analysisConverter = new BeanOutputConverter<>(AnalysisResult.class);
    private final BeanOutputConverter<FollowUpResult> followUpConverter = new BeanOutputConverter<>(FollowUpResult.class);
    private final BeanOutputConverter<RefineResult> refineConverter = new BeanOutputConverter<>(RefineResult.class);
    private final String analysisSchema = AnalysisSchema.forGemini(analysisConverter.getJsonSchema());
    private final String followUpSchema = AnalysisSchema.forGemini(followUpConverter.getJsonSchema());
    private final String refineSchema = AnalysisSchema.forGemini(refineConverter.getJsonSchema());

    // 실패하거나 JSON이 깨지면 1초 → 2초 간격으로 최대 3번 시도한다(기존 RAG 생성과 같은 정책)
    @Retryable(maxAttempts = 3, backoff = @Backoff(delay = 1000, multiplier = 2))
    // excludedAnchors: 다시 검토일 때 이미 카드가 있는 문장, resolvedGaps: 이미 반영한 빈틈(처음 검토면 둘 다 빈 목록)
    public AnalysisResult analyze(Long memoId, String title, String content,
                                  List<String> excludedAnchors, List<ResolvedGap> resolvedGaps) {
        ReviewAiCall call = new ReviewAiCall(
                memoId,
                ReviewAiCallType.ANALYSIS,
                properties.getAi().getModel(),
                ReviewPrompts.analysisSystem(properties.getMaxFindings()),
                ReviewPrompts.analysisUser(title, content, excludedAnchors, resolvedGaps, analysisConverter.getFormat())
        );
        return request(call, properties.getAi().getAnalysisTemperature(), analysisSchema, this::parseAnalysis);
    }

    @Recover
    public AnalysisResult recoverAnalyze(Exception e, Long memoId, String title, String content,
                                         List<String> excludedAnchors, List<ResolvedGap> resolvedGaps) {
        log.error("AI 검토 분석 실패(재시도 소진) [memoId={}, error={}]", memoId, e.getMessage(), e);
        throw new ReviewException(ReviewErrorCode.REVIEW_AI_FAILED);
    }

    // 사용자의 답을 읽고 더 물을지, 마무리할지, 원래 질문으로 돌아올지 정해 할 말을 만든다
    @Retryable(maxAttempts = 3, backoff = @Backoff(delay = 1000, multiplier = 2))
    public FollowUpResult followUp(FollowUpInput input) {
        ReviewAiCall call = new ReviewAiCall(
                input.memoId(),
                ReviewAiCallType.FOLLOW_UP,
                properties.getAi().getModel(),
                ReviewPrompts.followUpSystem(),
                ReviewPrompts.followUpUser(
                        input.memoTitle(),
                        input.memoContent(),
                        input.sectionLabel(),
                        input.anchorText(),
                        input.reason(),
                        input.evidence(),
                        formatDialogue(input.dialogue()),
                        input.canAsk(),
                        followUpConverter.getFormat()
                )
        );
        return request(call, properties.getAi().getQuestionTemperature(), followUpSchema, text -> parseFollowUp(text, input.canAsk()));
    }

    @Recover
    public FollowUpResult recoverFollowUp(Exception e, FollowUpInput input) {
        log.warn("AI 후속 질문 생성 실패(재시도 소진) [memoId={}, error={}]", input.memoId(), e.getMessage());
        throw new ReviewException(ReviewErrorCode.REVIEW_AI_FAILED);
    }

    // 답을 반영해 짚은 문장을 대신할 문장을 만든다. 대화에 없던 숫자가 나오면 버리고 다시 요청한다
    @Retryable(maxAttempts = 3, backoff = @Backoff(delay = 1000, multiplier = 2))
    public String refine(RefineInput input) {
        ReviewAiCall call = new ReviewAiCall(
                input.memoId(),
                ReviewAiCallType.REFINE,
                properties.getAi().getModel(),
                ReviewPrompts.refineSystem(),
                ReviewPrompts.refineUser(
                        input.memoContent(),
                        input.sectionLabel(),
                        input.anchorText(),
                        formatQuestionAnswers(input.questionAnswers()),
                        refineConverter.getFormat()
                )
        );
        return request(call, properties.getAi().getRefineTemperature(), refineSchema, text -> parseRefine(text, input));
    }

    @Recover
    public String recoverRefine(Exception e, RefineInput input) {
        log.warn("AI 다듬기 실패(재시도 소진) [memoId={}, error={}]", input.memoId(), e.getMessage());
        throw new ReviewException(ReviewErrorCode.REVIEW_AI_FAILED);
    }

    private String formatDialogue(List<DialogueLine> dialogue) {
        return dialogue.stream()
                .map(line -> (line.role() == ReviewMessageRole.USER ? "사용자: " : "도우미: ") + line.content())
                .collect(Collectors.joining("\n"));
    }

    private String formatQuestionAnswers(List<QuestionAnswers> questionAnswers) {
        return IntStream.range(0, questionAnswers.size())
                .mapToObj(i -> {
                    QuestionAnswers qa = questionAnswers.get(i);
                    return "%d. 질문: %s\n   답: %s".formatted(i + 1, qa.question(), String.join(" / ", qa.answers()));
                })
                .collect(Collectors.joining("\n"));
    }

    // 첫 줄은 짚은 문장을 대신할 문장, 둘째 줄부터는 그 아래에 붙을 "항목: 내용". 문서에 더할 내용이 없으면 빈 문자열
    private String parseRefine(String text, RefineInput input) {
        RefineResult result = refineConverter.convert(text);
        if (result == null) {
            throw new IllegalStateException("비어 있는 다듬기 응답");
        }
        if (!result.hasContent()) {
            return "";
        }

        String anchor = input.anchorText();
        String replacement = keepAnchorForm(result.replacement(), anchor);
        List<RefineResult.Supplement> supplements = result.supplements() == null ? List.of() : result.supplements();
        List<String> lines = new ArrayList<>(List.of(replacement));
        supplements.stream()
                .filter(line -> line.label() != null && !line.label().isBlank())
                .filter(line -> line.sentence() != null && !line.sentence().isBlank())
                .map(line -> oneLine(line.label()) + ": " + oneLine(line.sentence()))
                .forEach(lines::add);
        // 원래 문장 그대로이고 붙일 줄도 없으면 바뀌는 것이 없다
        if (lines.size() == 1 && replacement.equals(anchor)) {
            return "";
        }

        String refined = String.join("\n", lines);
        rejectNewNumbers(refined, input);
        return refined;
    }

    // 띄어쓰기·문장부호만 다르게 옮긴 문장은 원래 문장으로 되돌리고, 목록 기호는 원래 문장과 같게 맞춘다
    private String keepAnchorForm(String replacement, String anchor) {
        if (replacement == null || replacement.isBlank() || lettersOnly(replacement).equals(lettersOnly(anchor))) {
            return anchor;
        }
        Matcher marker = LIST_MARKER.matcher(anchor);
        return (marker.find() ? marker.group() : "") + LIST_MARKER.matcher(oneLine(replacement)).replaceFirst("");
    }

    // 숫자의 뜻을 바꾸는 기호(3~5, 3.5, -3, 10%)는 남긴다. 3-5와 3~5는 같은 범위로 본다
    private String lettersOnly(String text) {
        return text.replaceAll("(?<=\\d)\\s*[~∼～〜–-]\\s*(?=\\d)", "~")
                .replaceAll("(?<!\\d)[.~]|[.~](?!\\d)|-(?!\\d)|[^\\p{L}\\p{N}.~%-]", "");
    }

    private String oneLine(String text) {
        return text.strip().replaceAll("\\s*\\R\\s*", " ");
    }

    // "답에 없는 내용은 넣지 않는다"는 약속을 값싸게 지키는 장치: 원래 문장과 대화에 없던 숫자가 나오면 실패로 본다
    // 글자 포함이 아니라 숫자끼리 비교한다(1000 안의 100은 다른 숫자, 1,000과 1000은 같은 숫자)
    private void rejectNewNumbers(String refined, RefineInput input) {
        Set<String> knownNumbers = extractNumbers(input.rawText());
        knownNumbers.addAll(extractNumbers(input.anchorText()));
        // "응, 그렇게 할게"처럼 질문의 숫자를 받아들인 답도 있다
        input.questionAnswers().forEach(qa -> knownNumbers.addAll(extractNumbers(qa.question())));
        for (String number : extractNumbers(refined)) {
            if (!knownNumbers.contains(number)) {
                throw new IllegalStateException("답에 없던 숫자가 다듬은 문장에 들어감: " + number);
            }
        }
    }

    private Set<String> extractNumbers(String text) {
        Set<String> numbers = new HashSet<>();
        Matcher matcher = NUMBER.matcher(text);
        while (matcher.find()) {
            numbers.add(matcher.group().replace(",", ""));
        }
        return numbers;
    }

    // 한 번 호출하고, 응답을 해석하고, 성공/실패를 기록한다
    // responseSchema: Gemini에 강제할 응답 JSON 모양
    private <T> T request(ReviewAiCall call, double temperature, String responseSchema, Function<String, T> parser) {
        long startedAt = System.currentTimeMillis();
        String responseText = null;
        try {
            ChatResponse response = chatModel.call(new Prompt(
                    List.of(new SystemMessage(call.systemPrompt()), new UserMessage(call.userPrompt())),
                    GoogleGenAiChatOptions.builder()
                            .model(call.model())
                            .temperature(temperature)
                            .responseMimeType(JSON_MIME_TYPE)
                            .responseSchema(responseSchema)
                            .build()
            ));
            responseText = extractText(response);
            T parsed = parser.apply(responseText);
            logWriter.success(call, responseText, System.currentTimeMillis() - startedAt);
            return parsed;
        } catch (RuntimeException e) {
            logWriter.failure(call, responseText, e);
            throw e;
        }
    }

    private AnalysisResult parseAnalysis(String text) {
        AnalysisResult result = analysisConverter.convert(text);
        if (result == null || result.findings() == null) {
            throw new IllegalStateException("findings가 없는 분석 응답");
        }
        return result;
    }

    // 저장한 말이 질문인지 마무리인지는 물음표로 구분하므로(ReviewMessage), 판정과 어긋난 응답은 버리고 다시 요청한다
    private FollowUpResult parseFollowUp(String text, boolean canAsk) {
        FollowUpResult result = followUpConverter.convert(text);
        if (result == null || result.decision() == null || result.message() == null || result.message().isBlank()) {
            throw new IllegalStateException("판정이나 할 말이 없는 후속 응답");
        }
        boolean closing = result.decision().isClosing();
        if (closing == result.message().contains("?")) {
            throw new IllegalStateException("판정과 할 말이 어긋난 후속 응답: " + result.decision());
        }
        if (!closing && !canAsk) {
            throw new IllegalStateException("더 물을 수 없는데 질문한 후속 응답");
        }
        return new FollowUpResult(result.analysis(), result.decision(), result.message().trim());
    }

    private String extractText(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            throw new IllegalStateException("AI 응답이 비어 있음");
        }
        String text = response.getResult().getOutput().getText();
        if (text == null || text.isBlank()) {
            throw new IllegalStateException("AI 응답이 비어 있음");
        }
        return text;
    }
}
