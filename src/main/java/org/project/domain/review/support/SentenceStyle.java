package org.project.domain.review.support;

import java.util.regex.Pattern;

// 짚은 문장의 끝맺음으로 문체를 정한다. AI에게 짐작하게 하면 "~한다" 글에 "~함"을 섞어 써서 서버가 정해 알려 준다
public enum SentenceStyle {

    FORMAL("모든 문장을 \"~합니다\", \"~입니다\", \"~로 봅니다\"처럼 끝낸다. \"~함\", \"~한다\"로 끝내지 않는다."),
    POLITE("모든 문장을 \"~해요\", \"~예요\", \"~로 봐요\"처럼 끝낸다. \"~함\", \"~한다\"로 끝내지 않는다."),
    PLAIN("모든 문장을 \"~한다\", \"~이다\", \"~로 본다\"처럼 \"다\"로 끝낸다. \"~함\", \"~임\", \"~로 봄\"으로 끝내지 않는다."),
    MEMO("모든 문장을 \"~함\", \"~로 봄\"이나 명사로 짧게 끝낸다. \"~한다\", \"~합니다\"로 끝내지 않는다."),
    OTHER_LANGUAGE("label과 sentence까지 모두 원래 문장과 같은 언어로 쓴다. 한국어로 쓰지 않는다.");

    private static final Pattern HANGUL = Pattern.compile("[가-힣]");

    private final String instruction;

    SentenceStyle(String instruction) {
        this.instruction = instruction;
    }

    public String instruction() {
        return instruction;
    }

    public static SentenceStyle of(String sentence) {
        if (!HANGUL.matcher(sentence).find()) {
            return OTHER_LANGUAGE;
        }
        // 마침표, 따옴표, 굵게 표시 같은 끝의 기호는 빼고 본다
        String ending = sentence.replaceAll("[^\\p{L}\\p{N}]+$", "");
        if (ending.endsWith("니다")) {
            return FORMAL;
        }
        if (ending.endsWith("요")) {
            return POLITE;
        }
        return ending.endsWith("다") ? PLAIN : MEMO;
    }
}
