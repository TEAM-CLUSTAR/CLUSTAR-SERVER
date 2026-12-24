package org.project.domain.review.support;

import java.util.regex.Pattern;

// 첫 질문은 해결 방법을 내놓으라고 묻지 않고 글쓴이의 생각을 묻는다.
// 프롬프트로 막아도 가끔 "어떻게 대처하시나요?"로 끝나서, 다시 요청하지 않고 끝맺음만 바꾼다
public final class QuestionStyle {

    private static final String SOLUTION_VERB = "(?:처리|대처|대비|대응|해결|방지|예방|보완|개선|구제)";

    // 마지막 문장이 "어떻게 (동시에) 대처하실 예정인가요?"처럼 끝날 때만 맞는다
    private static final Pattern ASKS_SOLUTION =
            Pattern.compile("어떻게 " + SOLUTION_VERB + "(?:하|할|되|될|해)[^?.,]{0,20}\\?$");

    // "상황에서는 어떻게 보시나요?"는 어색하므로 "상황은"으로 잇는다
    private static final Pattern PLACE_PARTICLE = Pattern.compile("(상황|경우|때)(?:에서는|에는|에서|에) 어떻게 보시나요\\?$");

    private QuestionStyle() {
    }

    public static String askThought(String question) {
        String text = question.strip();
        String replaced = ASKS_SOLUTION.matcher(text).replaceFirst("어떻게 보시나요?");
        if (replaced.equals(text)) {
            return text;
        }
        return PLACE_PARTICLE.matcher(replaced)
                .replaceFirst(match -> match.group(1) + (match.group(1).equals("경우") || match.group(1).equals("때") ? "는" : "은")
                        + " 어떻게 보시나요?");
    }
}
