package com.callback.compatibility.scoring;

import com.callback.compatibility.model.MatchVerdict;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class MatchAssessmentTest {

    @ParameterizedTest(name = "{0},{1},{2},{3} -> {4} {5}")
    @CsvSource({
            // overall boundaries
            "49, 49, 49, 49,   49, LOW",
            "50, 50, 50, 50,   50, AVERAGE",
            "74, 74, 74, 74,   74, AVERAGE",
            "75, 75, 75, 75,   75, STRONG",
            // skills override, with high other scores
            "39, 100, 100, 100,   85, LOW",
            "40, 100, 100, 100,   85, STRONG",
            // x.5 rounds up, and the verdict follows the rounded score
            "50, 50, 49, 49,   50, AVERAGE",
            "75, 75, 74, 74,   75, STRONG",
            // x.25 rounds down
            "50, 49, 49, 49,   49, LOW",
    })
    void overallScoreAndVerdict(int skills, int experience, int keywords, int similarity,
                                int overall, MatchVerdict verdict) {
        assertThat(MatchAssessment.of(skills, experience, keywords, similarity))
                .isEqualTo(new MatchAssessment(overall, verdict));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
            "null, 80, 80, 80",
            "80, null, 80, 80",
            "80, 80, null, 80",
            "80, 80, 80, null",
    })
    void anyMissingScoreGivesNeither(Integer skills, Integer experience, Integer keywords, Integer similarity) {
        assertThat(MatchAssessment.of(skills, experience, keywords, similarity)).isEqualTo(MatchAssessment.NONE);
    }

    @Test
    void noneIsBothNull() {
        assertThat(MatchAssessment.NONE.overallScore()).isNull();
        assertThat(MatchAssessment.NONE.verdict()).isNull();
    }
}
