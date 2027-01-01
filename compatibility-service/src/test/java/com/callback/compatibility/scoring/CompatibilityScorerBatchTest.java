package com.callback.compatibility.scoring;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.retry.NonTransientAiException;

import java.util.List;
import java.util.stream.IntStream;

import static com.callback.compatibility.scoring.FakeChatModel.entry;
import static com.callback.compatibility.scoring.FakeChatModel.judgments;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The batched judgment and the scoring call, against a fake model. No Groq. */
class CompatibilityScorerBatchTest {

    private static final List<RequirementEvidence> EVIDENCE = List.of(
            new RequirementEvidence("Kafka", List.of("Built Kafka\n   consumers", "Ran topics", "third chunk")),
            new RequirementEvidence("PostgreSQL", List.of("Tuned PostgreSQL queries")));

    private static final String ALL_SUPPORTED = judgments(
            entry(1, true, "built kafka consumers", ""), entry(2, true, "Tuned PostgreSQL", ""));

    @Test
    void allSupportedLeavesNoGaps() {
        ScoreBreakdown result = new FakeChatModel(ALL_SUPPORTED).scorer().score("JD", EVIDENCE);

        assertThat(result.suggestions()).isEmpty();
        assertThat(result.skillsOverlap()).isEqualTo(80);
        assertThat(result.semanticSimilarity()).isEqualTo(50);
    }

    @Test
    void mixedVerdictsKeepOnlyTheGapsInRequirementOrder() {
        FakeChatModel model = new FakeChatModel(judgments(
                entry(2, false, "", "Not shown in your resume: PostgreSQL."),
                entry(1, true, "Ran topics", "")));

        assertThat(model.scorer().score("JD", EVIDENCE).suggestions()).containsExactly(
                new TweakSuggestion("PostgreSQL", "Not shown in your resume: PostgreSQL."));
    }

    // Invented, taken from another requirement, cut from the evidence sent, or missing.
    @ParameterizedTest
    @ValueSource(strings = {"Ran Kafka in production", "Tuned PostgreSQL queries", "third chunk", ""})
    void aSupportedVerdictWhoseQuoteIsNotInItsEvidenceIsAGap(String quote) {
        FakeChatModel model = new FakeChatModel(judgments(
                entry(1, true, quote, ""), entry(2, true, "Tuned PostgreSQL", "")));

        assertThat(model.scorer().score("JD", EVIDENCE).suggestions())
                .containsExactly(new TweakSuggestion("Kafka", CompatibilityScorer.notShown("Kafka")));
    }

    @Test
    void aMissingOrDuplicateIndexRetriesTheWholeCall() {
        FakeChatModel model = new FakeChatModel(
                judgments(entry(1, false, "", "x")),
                judgments(entry(1, false, "", "x"), entry(1, false, "", "x")),
                judgments(entry(1, false, "", "x"), entry(3, false, "", "x")),
                ALL_SUPPORTED);

        assertThat(model.scorer().score("JD", EVIDENCE).suggestions()).isEmpty();
        assertThat(model.judgmentPrompts).hasSize(4);
    }

    @Test
    void failsAfterTheLastAttemptWithoutScoring() {
        FakeChatModel model = new FakeChatModel("not json");

        assertThatThrownBy(() -> model.scorer().score("JD", EVIDENCE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Model failed to return a valid judgment after 4 attempts");
        assertThat(model.judgmentPrompts).hasSize(4);
        assertThat(model.scoringCalls).isZero();
    }

    @Test
    void keepsTheProvidersFailureAsTheCauseSoTheReasonCanNameIt() {
        NonTransientAiException invalidKey = new NonTransientAiException("HTTP 401 - Invalid API Key");

        assertThatThrownBy(() -> new FakeChatModel(invalidKey).scorer().score("JD", EVIDENCE)).hasCause(invalidKey);
    }

    @Test
    void aSpentDailyQuotaFailsAtTheFirst429() {
        FakeChatModel model = new FakeChatModel(RequirementExtractorRetryTest.TPD_LIMIT, ALL_SUPPORTED);

        assertThatThrownBy(() -> model.scorer().score("JD", EVIDENCE))
                .isInstanceOf(GroqQuotaExhaustedException.class);
        assertThat(model.judgmentPrompts).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 11, 40})
    void anyNumberOfRequirementsTakesOneJudgmentCallAndOneScoringCall(int count) {
        List<RequirementEvidence> evidence = IntStream.range(0, count)
                .mapToObj(i -> new RequirementEvidence("R" + i, List.of("x".repeat(1000), "y".repeat(1000))))
                .toList();
        FakeChatModel model = new FakeChatModel(judgments(IntStream.rangeClosed(1, count)
                .mapToObj(i -> entry(i, false, "", "Not shown in your resume.")).toArray(String[]::new)));
        ModelUsage usage = new ModelUsage();

        model.scorer().score("JD", evidence, usage);

        assertThat(model.judgmentPrompts).hasSize(1);
        assertThat(model.scoringCalls).isOne();
        assertThat(usage.calls()).isEqualTo(2);
        assertThat(usage.totalTokens()).isEqualTo(240);
        // Evidence is capped however long the chunks are: 10,000 characters plus labels.
        assertThat(model.judgmentPrompts.get(0).getContents().length()).isLessThan(15_000);
    }

    @Test
    void theJudgeGetsAStrictSchemaAndTheHonestyRules() {
        FakeChatModel model = new FakeChatModel(ALL_SUPPORTED);

        model.scorer().score("JD", EVIDENCE);

        assertThat(model.judgmentPrompts.get(0).getContents().replaceAll("\\s+", " "))
                .contains("only reframe or emphasise experience that the evidence actually shows")
                .contains("Not shown in your resume")
                .contains("Never write a sample resume bullet")
                .contains("Never state a number of years")
                .contains("REQUIREMENT 2: PostgreSQL")
                .doesNotContain("third chunk");
        OpenAiChatOptions options = (OpenAiChatOptions) model.judgmentPrompts.get(0).getOptions();
        assertThat(options.getResponseFormat().getJsonSchema().getStrict()).isTrue();
    }
}
