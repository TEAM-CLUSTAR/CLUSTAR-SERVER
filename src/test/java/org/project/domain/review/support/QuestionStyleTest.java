package org.project.domain.review.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("QuestionStyle 테스트")
class QuestionStyleTest {

    @ParameterizedTest
    @DisplayName("해결 방법을 묻는 끝맺음은 생각을 묻는 말로 바꾼다")
    @CsvSource(delimiter = '|', value = {
            "취소를 원하시는 고객은 어떻게 대처하시나요?|취소를 원하시는 고객은 어떻게 보시나요?",
            "장비가 젖어 곤란해지는 상황은 어떻게 대처하실 예정인가요?|장비가 젖어 곤란해지는 상황은 어떻게 보시나요?",
            "동시에 수정할 때 생기는 덮어씌움 현상은 어떻게 방지되는지 생각하고 계신가요?|동시에 수정할 때 생기는 덮어씌움 현상은 어떻게 보시나요?",
            "신청이 몰리는 상황에서는 어떻게 처리하나요?|신청이 몰리는 상황은 어떻게 보시나요?",
            "기한을 넘긴 경우에는 어떻게 해결할 생각인가요?|기한을 넘긴 경우는 어떻게 보시나요?"
    })
    void replacesSolutionQuestion(String question, String expected) {
        assertThat(QuestionStyle.askThought(question)).isEqualTo(expected);
    }

    @ParameterizedTest
    @DisplayName("생각이나 이유를 묻는 질문은 그대로 둔다")
    @ValueSource(strings = {
            "신청자가 주민인지는 어떻게 다루려 하시나요?",
            "기한 내에 확인하지 못한 지원자도 동일하게 처리하시나요?",
            "'어떻게 처리할지 정한다'고 하셨는데, 그렇게 보신 이유는 무엇인가요?",
            "이 기준에서 어떻게 해석하시나요?"
    })
    void keepsThoughtQuestion(String question) {
        assertThat(QuestionStyle.askThought(question)).isEqualTo(question);
    }
}
