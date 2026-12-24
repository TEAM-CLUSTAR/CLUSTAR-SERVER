package org.project.domain.review.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("AppliedTextInserter 테스트")
class AppliedTextInserterTest {

    private static final String CONTENT = """
            2. 타깃
            전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.
            판매자는 졸업 예정자와 3~4학년이다.""";

    @Test
    @DisplayName("짚은 문장이 있는 줄 바로 다음 줄에 넣는다")
    void insertsAfterAnchorLine() {
        String result = AppliedTextInserter.insertAfterAnchorLine(
                CONTENT, "2. 타깃", "전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.", "선정 기준: 많이 사기 때문이다.").orElseThrow();

        assertThat(result).isEqualTo("""
                2. 타깃
                전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.
                선정 기준: 많이 사기 때문이다.
                판매자는 졸업 예정자와 3~4학년이다.""");
    }

    @Test
    @DisplayName("짚은 문장이 마지막 줄이면 본문 끝에 새 줄로 붙인다")
    void insertsAtEndWhenLastLine() {
        String result = AppliedTextInserter.insertAfterAnchorLine(
                CONTENT, "2. 타깃", "판매자는 졸업 예정자와 3~4학년이다.", "판매자 기준: 책이 남는 학년이다.").orElseThrow();

        assertThat(result).endsWith("판매자는 졸업 예정자와 3~4학년이다.\n판매자 기준: 책이 남는 학년이다.");
    }

    @Test
    @DisplayName("짚은 문장이 줄 중간에 있어도 그 줄이 끝난 다음에 넣는다(문장을 쪼개지 않음)")
    void insertsAfterWholeLine() {
        String content = "학생회가 사물함 관리를 맡는다. 비밀번호는 문자로 보낸다.\n다음 줄";

        String result = AppliedTextInserter.insertAfterAnchorLine(content, "", "학생회가 사물함 관리를 맡는다.", "추가 문장").orElseThrow();

        assertThat(result).isEqualTo("학생회가 사물함 관리를 맡는다. 비밀번호는 문자로 보낸다.\n추가 문장\n다음 줄");
    }

    @Test
    @DisplayName("반영 문장이 여러 줄이면 그대로 여러 줄로 들어간다")
    void insertsMultiLineText() {
        String result = AppliedTextInserter.insertAfterAnchorLine(
                CONTENT, "2. 타깃", "전공책이 필요한 1~2학년 재학생을 주 사용자로 한다.", "줄1\n줄2").orElseThrow();

        assertThat(result).contains("주 사용자로 한다.\n줄1\n줄2\n판매자는");
    }

    @Test
    @DisplayName("본문에서 짚은 문장을 찾지 못하면 비어 있다")
    void anchorMissing_empty() {
        assertThat(AppliedTextInserter.insertAfterAnchorLine(CONTENT, "2. 타깃", "지워진 문장이다.", "추가")).isEmpty();
    }

    @Test
    @DisplayName("같은 문장이 두 장에 있으면 카드의 소제목 아래 문장 다음 줄에 넣는다")
    void duplicatedSentence_insertsInSection() {
        String content = "1. 배경\n세부 내용은 추후 정한다.\n3. 거래 방식\n세부 내용은 추후 정한다.\n끝";

        String result = AppliedTextInserter.insertAfterAnchorLine(content, "3. 거래 방식", "세부 내용은 추후 정한다.", "추가").orElseThrow();

        assertThat(result).isEqualTo("1. 배경\n세부 내용은 추후 정한다.\n3. 거래 방식\n세부 내용은 추후 정한다.\n추가\n끝");
    }

    private static final String LIST = """
            ## 전형
            1. 서류
               - 경험이 많은 지원자 우선. 그 밖은 추첨
            2. 면접""";

    @Test
    @DisplayName("교체: 짚은 문장만 바꾸고 목록 기호와 같은 줄의 뒤 문장은 남기며, 되돌리면 처음 본문이 된다")
    void replaceAndRestore_keepsRestOfLine() {
        String applied = "경험은 가산점만 부여.\n이유: 신입생은 경험이 적음";

        var replaced = AppliedTextInserter.replaceAnchor(LIST, "전형", "경험이 많은  지원자 우선.", applied).orElseThrow();

        assertThat(replaced.content()).isEqualTo("""
                ## 전형
                1. 서류
                   - 경험은 가산점만 부여. 그 밖은 추첨
                이유: 신입생은 경험이 적음
                2. 면접""");
        assertThat(replaced.originalText()).isEqualTo("경험이 많은 지원자 우선.");
        assertThat(AppliedTextInserter.restoreAnchor(replaced.content(), applied, replaced.originalText())).contains(LIST);
    }

    @Test
    @DisplayName("교체: 마지막 줄의 문장도 바꾸고 되돌린다")
    void replaceAndRestore_lastLine() {
        var replaced = AppliedTextInserter.replaceAnchor(CONTENT, "2. 타깃", "판매자는 졸업 예정자와 3~4학년이다.", "판매자는 졸업생이다.").orElseThrow();

        assertThat(replaced.content()).endsWith("\n판매자는 졸업생이다.");
        assertThat(AppliedTextInserter.restoreAnchor(replaced.content(), "판매자는 졸업생이다.", replaced.originalText())).contains(CONTENT);
    }

    @Test
    @DisplayName("교체: 짚은 문장을 못 찾으면 비어 있다")
    void replace_anchorMissing_empty() {
        assertThat(AppliedTextInserter.replaceAnchor(CONTENT, "2. 타깃", "지워진 문장이다.", "고친 문장")).isEmpty();
    }

    @Test
    @DisplayName("되돌리기: 넣은 문장이 없거나, 아래 줄에 이어 썼거나, 똑같은 곳이 둘이면 되돌리지 않는다")
    void restore_uncertain_empty() {
        assertThat(AppliedTextInserter.restoreAnchor("다른 본문", "고친 문장\n이유: 가", "원래")).isEmpty();
        assertThat(AppliedTextInserter.restoreAnchor("고친 문장\n이유: 가나다", "고친 문장\n이유: 가", "원래")).isEmpty();
        assertThat(AppliedTextInserter.restoreAnchor("고친 문장\n끝\n고친 문장", "고친 문장", "원래")).isEmpty();
    }
}
