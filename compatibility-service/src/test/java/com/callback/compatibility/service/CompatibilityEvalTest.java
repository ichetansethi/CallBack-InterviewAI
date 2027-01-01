package com.callback.compatibility.service;

import com.callback.compatibility.model.MatchVerdict;
import com.callback.compatibility.scoring.MatchAssessment;
import com.callback.compatibility.scoring.ModelUsage;
import com.callback.compatibility.scoring.ScoreBreakdown;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verdicts for three test resumes against one job description, through the real pipeline. Opt-in:
 * it spends about 12 Groq requests (4 per resume, more if any is retried).
 *
 * <p>Put in {@code src/test/resources/eval/}, as .pdf or .txt: the job description (file name
 * containing "jd") and the resumes (names containing "strong", "average_match_2" and "low"). It
 * needs GROQ_API_KEY, Postgres with pgvector and Ollama; for the compose database set
 * {@code COMPATIBILITY_DB_URL=jdbc:postgresql://localhost:<port>/callback_compatibility}. Run:
 * {@code RUN_PROMPT_EVAL=true ./mvnw test -pl compatibility-service -am
 * -Dtest=CompatibilityEvalTest -Dsurefire.failIfNoSpecifiedTests=false}
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfEnvironmentVariable(named = "RUN_PROMPT_EVAL", matches = "true")
@Tag("integration")
class CompatibilityEvalTest {

    private static final Path EVAL = Path.of("src/test/resources/eval");
    /** Lets the tokens-per-minute window drain between resumes. */
    private static final long SPACING_MS = 60_000;

    @Autowired
    private AnalysisPipeline pipeline;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void theThreeResumesGetTheirExpectedVerdicts() throws Exception {
        String jd = read("jd");
        Map<String, MatchVerdict> expected = new LinkedHashMap<>();
        expected.put("strong", MatchVerdict.STRONG);
        expected.put("average_match_2", MatchVerdict.AVERAGE);
        expected.put("low", MatchVerdict.LOW);

        List<MatchVerdict> actual = new ArrayList<>();
        for (String name : expected.keySet()) {
            if (!actual.isEmpty()) {
                Thread.sleep(SPACING_MS);
            }
            String resume = read(name);
            UUID resumeId = UUID.randomUUID();
            ModelUsage usage = new ModelUsage();
            try {
                ScoreBreakdown result = pipeline.run(jd, resume, resumeId, usage);
                MatchAssessment assessment = MatchAssessment.of(result.skillsOverlap(), result.experienceMatch(),
                        result.keywordCoverage(), result.semanticSimilarity());
                actual.add(assessment.verdict());
                System.out.printf("%n== %s: %s (overall %d), expected %s%nskillsOverlap=%d experienceMatch=%d "
                                + "keywordCoverage=%d semanticSimilarity=%d%nmodelCalls=%d totalTokens=%d%n",
                        name, assessment.verdict(), assessment.overallScore(), expected.get(name),
                        result.skillsOverlap(), result.experienceMatch(), result.keywordCoverage(),
                        result.semanticSimilarity(), usage.calls(), usage.totalTokens());
                result.suggestions().forEach(s -> System.out.println("- " + s.jdRequirement() + ": " + s.suggestion()));
            } finally {
                jdbcTemplate.update("DELETE FROM vector_store WHERE metadata->>'resumeId' = ?", resumeId.toString());
            }
        }
        assertThat(actual).containsExactlyElementsOf(expected.values());
    }

    /** The one eval file whose name contains the word. */
    private static String read(String word) throws IOException {
        List<Path> matches;
        try (Stream<Path> files = Files.list(EVAL)) {
            matches = files.filter(f -> {
                String name = f.getFileName().toString().toLowerCase();
                return name.contains(word) && (name.endsWith(".pdf") || name.endsWith(".txt"));
            }).toList();
        }
        assertThat(matches).as("files in %s containing \"%s\"", EVAL, word).hasSize(1);
        if (matches.get(0).toString().toLowerCase().endsWith(".txt")) {
            return Files.readString(matches.get(0));
        }
        try (PDDocument pdf = PDDocument.load(matches.get(0).toFile())) {
            return new PDFTextStripper().getText(pdf);
        }
    }
}
