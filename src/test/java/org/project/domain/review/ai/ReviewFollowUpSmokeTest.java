package org.project.domain.review.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.google.genai.Client;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.project.domain.review.ai.dto.DialogueLine;
import org.project.domain.review.ai.dto.FollowUpInput;
import org.project.domain.review.ai.dto.FollowUpResult;
import org.project.domain.review.ai.dto.QuestionAnswers;
import org.project.domain.review.ai.dto.RefineInput;
import org.project.domain.review.config.ReviewProperties;
import org.project.domain.review.entity.ReviewMessageRole;
import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.mockito.Mockito.mock;

// 임시: 실제 Gemini로 답변 판정(더 묻기·마무리·돌아오기)과 문장 다듬기를 확인하는 수동 실행용(REVIEW_FOLLOWUP_SMOKE=true일 때만 실행)
// REVIEW_EVAL_TASK=refine이면 다듬기, 아니면 답변 판정
// REVIEW_EVAL_DATASET: 후속대화_데이터.jsonl 경로, REVIEW_EVAL_ONLY: 고를 예시 ID(쉼표). 프롬프트 예시로 쓴 D02·D12·D17은 평가에서 뺀다
// 결과는 build/review-smoke/{REVIEW_EVAL_LABEL}.json에 남긴다
@EnabledIfEnvironmentVariable(named = "REVIEW_FOLLOWUP_SMOKE", matches = "true")
class ReviewFollowUpSmokeTest {

    // 무료 한도(분당 15회)를 넘지 않게 하나씩 간격을 두고 부른다
    private static final long INTERVAL_MS = 4500;

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    @Test
    void evaluate() throws Exception {
        ReviewAiClient client = client();
        boolean refine = "refine".equals(System.getenv("REVIEW_EVAL_TASK"));
        List<String> only = List.of(System.getenv("REVIEW_EVAL_ONLY").split(","));

        List<Future<Map<String, Object>>> futures = new ArrayList<>();
        try (Closer pool = new Closer(Executors.newSingleThreadExecutor())) {
            for (String line : Files.readAllLines(Path.of(System.getenv("REVIEW_EVAL_DATASET")))) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode row = mapper.readTree(line);
                if (only.contains(row.get("example_id").asText())) {
                    futures.add(pool.executor().submit(() -> call(client, row, refine)));
                }
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Future<Map<String, Object>> future : futures) {
                rows.add(future.get());
            }
            Path out = Path.of("build/review-smoke", System.getenv("REVIEW_EVAL_LABEL") + ".json");
            Files.createDirectories(out.getParent());
            mapper.writeValue(out.toFile(), rows);
        }
    }

    private Map<String, Object> call(ReviewAiClient client, JsonNode row, boolean refine) {
        JsonNode gap = row.get("selected_gap");
        List<DialogueLine> dialogue = new ArrayList<>();
        row.get("history").forEach(line -> dialogue.add(new DialogueLine(
                "user".equals(line.get("role").asText()) ? ReviewMessageRole.USER : ReviewMessageRole.AI,
                line.get("content").asText())));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", row.get("example_id").asText());
        result.put("expected", row.get("expected_action").asText());
        result.put("dialogue", dialogue);
        result.put("good", row.get("good_response").asText());
        long startedAt = System.currentTimeMillis();
        try {
            if (refine) {
                result.put("anchor", gap.get("anchor").asText());
                result.put("gold", row.get("refined_text").asText());
                result.put("actual", client.refine(refineInput(row.get("document").asText(), gap.get("anchor").asText(), dialogue)));
            } else {
                judge(client, row, gap, dialogue, result);
            }
        } catch (RuntimeException e) {
            result.put("actual", "error");
            Throwable root = e;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            result.put("message", e.getMessage() + " / " + root.getMessage());
        }
        long elapsed = System.currentTimeMillis() - startedAt;
        result.put("latencyMs", elapsed);
        try {
            Thread.sleep(Math.max(0, INTERVAL_MS - elapsed));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return result;
    }

    private void judge(ReviewAiClient client, JsonNode row, JsonNode gap, List<DialogueLine> dialogue, Map<String, Object> result) {
        FollowUpResult followUp = client.followUp(new FollowUpInput(null, null, "", row.get("document").asText(), "",
                gap.get("anchor").asText(), gap.get("card_detail").asText(), gap.get("reason").asText(), dialogue, true));
        result.put("actual", followUp.decision().name().toLowerCase());
        result.put("analysis", followUp.analysis());
        result.put("message", followUp.message());
    }

    private RefineInput refineInput(String content, String anchor, List<DialogueLine> dialogue) {
        List<QuestionAnswers> questionAnswers = new ArrayList<>();
        for (int i = 0; i + 1 < dialogue.size(); i += 2) {
            questionAnswers.add(new QuestionAnswers(dialogue.get(i).content(), List.of(dialogue.get(i + 1).content())));
        }
        return new RefineInput(null, content, "", anchor, questionAnswers);
    }

    private ReviewAiClient client() {
        ReviewProperties properties = new ReviewProperties();
        properties.getAi().setModel("gemini-2.5-flash");
        properties.getAi().setQuestionTemperature(0.3);
        properties.getAi().setRefineTemperature(0.1);
        GoogleGenAiChatModel chatModel = GoogleGenAiChatModel.builder()
                .genAiClient(Client.builder().apiKey(System.getenv("GOOGLE_AI_API_KEY")).build())
                .defaultOptions(GoogleGenAiChatOptions.builder().model("gemini-2.5-flash").build())
                .build();
        return new ReviewAiClient(chatModel, properties, mock(ReviewAiCallLogWriter.class));
    }

    private record Closer(ExecutorService executor) implements AutoCloseable {
        @Override
        public void close() {
            executor.shutdownNow();
        }
    }
}
