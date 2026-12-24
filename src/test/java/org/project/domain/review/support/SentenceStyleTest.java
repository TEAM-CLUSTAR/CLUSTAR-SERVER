package org.project.domain.review.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SentenceStyle 테스트")
class SentenceStyleTest {

    @ParameterizedTest
    @DisplayName("문장 끝을 보고 문체를 정한다(끝의 기호는 무시)")
    @CsvSource(delimiter = '|', value = {
            "해당 예약을 노쇼로 처리합니다. | FORMAL",
            "다시 제출할 수 있어요. | POLITE",
            "**픽업 완료**로 자동 변경한다.** | PLAIN",
            "지원자에게 우선 점수 줌 | MEMO",
            "사전 동의 필요 | MEMO",
            "빠른 검토가 중요 | MEMO",
            "사전 동의가 필요해요. | POLITE",
            "지원 대상이 아니다. | PLAIN",
            "지원 대상이 아닙니다. | FORMAL",
            "기존 주문·결제 기능 (그대로 유지) | MEMO",
            "Volunteers are assigned in order. | OTHER_LANGUAGE"
    })
    void of(String sentence, SentenceStyle expected) {
        assertThat(SentenceStyle.of(sentence)).isEqualTo(expected);
    }
}
