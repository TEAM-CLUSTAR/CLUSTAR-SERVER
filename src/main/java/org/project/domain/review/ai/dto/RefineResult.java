package org.project.domain.review.ai.dto;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import java.util.List;

// 다듬기 응답 JSON. 스키마가 이름순으로 나가므로 생각(analysis) → 넣을 내용 유무 → 문장 순서가 되도록 이름을 지었다
public record RefineResult(
        @JsonPropertyDescription("먼저 쓴다. 모든 답에서 문서에 더할 내용을 '1) … 2) …'로 빠짐없이 짧게 나열하고, 원래 문장을 고치는 것인지 더하는 것인지 적는다. 없으면 '없음'")
        String analysis,

        @JsonPropertyDescription("답에 문서에 더할 내용이 있으면 true. 모름·그만·대신 정해 달라는 말·잡담·글 내용 반복뿐이면 false")
        boolean hasContent,

        @JsonPropertyDescription("원래 문장을 대신할 문장. 답이 기준·범위를 바꿨을 때만 고쳐 쓰고, 아니면 원래 문장을 한 글자도 바꾸지 않고 복사. hasContent가 false면 빈 문자열")
        String replacement,

        @JsonPropertyDescription("원래 문장 바로 아래에 붙일 '항목: 내용' 줄. replacement에 담은 내용은 다시 쓰지 않는다. 더할 것이 없으면 빈 배열")
        List<Supplement> supplements
) {

    public record Supplement(
            @JsonPropertyDescription("내용을 요약한 짧은 명사구. 콜론 없이")
            String label,

            @JsonPropertyDescription("[문체]의 끝맺음으로 쓴 한 문장")
            String sentence
    ) {
    }
}
