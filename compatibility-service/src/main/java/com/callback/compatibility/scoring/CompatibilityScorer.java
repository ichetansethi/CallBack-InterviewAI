package com.callback.compatibility.scoring;

import com.callback.ai.call.ModelCallTimeout;
import com.callback.ai.usage.TokenUsageLoggingAdvisor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Scores a resume against a job description in two model calls: one that judges every requirement
 * at once, and one that gives the four scores.
 *
 * <ul>
 *   <li>Whether a requirement is met is judged by the model reading the actual evidence text, not by
 *   an embedding-similarity threshold: cosine scores were found not to separate "resume covers this"
 *   from "resume doesn't" (covered requirements scored ~0.49 to ~0.59 on one short resume, fully
 *   overlapping the absent ones).</li>
 *   <li>Judging all requirements in one call was tried and rejected on small local models, which
 *   sometimes flagged a well-evidenced requirement and missed the real gap; this class then judged
 *   one requirement at a time with three votes each. It is batched again with gpt-oss-120b because
 *   of the request budget (10 a minute, 100 a day): three votes per requirement cost about 35
 *   requests an analysis.</li>
 *   <li>The guard that replaces the votes: a "supported" verdict counts only if the quote the model
 *   gives appears in that requirement's evidence. It catches invented or borrowed evidence, not a
 *   real quote that does not actually support the requirement, and not a wrong "unsupported".</li>
 *   <li>The judgment uses a strict JSON schema; the scores still come from a submitScores tool call
 *   in their own exchange.</li>
 * </ul>
 */
@Service
public class CompatibilityScorer {

    private static final Logger log = LoggerFactory.getLogger(CompatibilityScorer.class);
    private static final int MAX_ATTEMPTS = 4;
    private static final int CHUNKS_PER_REQUIREMENT = 2;
    private static final int MAX_CHUNK_CHARS = 300;
    private static final int MAX_REQUIREMENT_CHARS = 200;
    /** All requirements' evidence together, about 2,500 tokens. */
    private static final int EVIDENCE_CHAR_BUDGET = 10_000;
    private static final Pattern WHITESPACE = Pattern.compile("(?U)\\s+");
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Hard wall-clock cap per model exchange. Observed in practice: a local 3B model can fall
     * into a degenerate tool-call repetition loop (repeatedly calling a tool with the same garbage
     * or duplicate arguments, sometimes never terminating) — Spring AI's internal tool-execution
     * loop has no built-in round cap to catch this. Without this timeout, a single request could
     * hang indefinitely instead of failing loudly and letting the retry loop take over. Enforced by
     * common-ai's ModelCallTimeout, shared with question-service and voice-orchestrator.
     */
    private static final Duration MODEL_CALL_TIMEOUT = Duration.ofSeconds(30);

    private final ChatClient chatClient;
    private final RateLimitBackoff backoff;

    @Autowired
    public CompatibilityScorer(ChatClient.Builder chatClientBuilder) {
        this(chatClientBuilder.build(), new RateLimitBackoff());
    }

    CompatibilityScorer(ChatClient chatClient, RateLimitBackoff backoff) {
        this.chatClient = chatClient;
        this.backoff = backoff;
    }

    private <T> T callWithTimeout(Supplier<T> modelCall) {
        return ModelCallTimeout.call(MODEL_CALL_TIMEOUT, modelCall);
    }

    public ScoreBreakdown score(String jobDescriptionText, List<RequirementEvidence> requirementEvidence) {
        return score(jobDescriptionText, requirementEvidence, new ModelUsage());
    }

    public ScoreBreakdown score(String jobDescriptionText, List<RequirementEvidence> requirementEvidence,
                                ModelUsage usage) {
        List<RequirementEvidence> trimmed = trim(requirementEvidence);
        List<TweakSuggestion> suggestions = trimmed.isEmpty() ? List.of() : judge(trimmed, usage);

        int[] scores = collectScores(jobDescriptionText, buildEvidenceBlock(trimmed), usage);

        return new ScoreBreakdown(scores[0], scores[1], scores[2], scores[3], suggestions);
    }

    /**
     * What is sent to the model: the two best chunks per requirement, each cut to a share of a fixed
     * character budget, so the input stays near 2,000-3,000 tokens for a normal job description
     * (the free tier allows 8,000 tokens a minute).
     */
    private static List<RequirementEvidence> trim(List<RequirementEvidence> evidence) {
        if (evidence.isEmpty()) {
            return evidence;
        }
        int chunkChars = Math.min(MAX_CHUNK_CHARS, EVIDENCE_CHAR_BUDGET / (CHUNKS_PER_REQUIREMENT * evidence.size()));
        return evidence.stream()
                .map(re -> new RequirementEvidence(cut(re.requirement(), MAX_REQUIREMENT_CHARS),
                        re.evidenceChunks().stream()
                                .limit(CHUNKS_PER_REQUIREMENT)
                                .map(chunk -> cut(chunk, chunkChars))
                                .toList()))
                .toList();
    }

    private static String cut(String text, int max) {
        String flat = WHITESPACE.matcher(text).replaceAll(" ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max);
    }

    /** The gaps, from one batched call. A response that does not cover each requirement once is retried. */
    private List<TweakSuggestion> judge(List<RequirementEvidence> evidence, ModelUsage usage) {
        String numbered = IntStream.range(0, evidence.size())
                .mapToObj(i -> "REQUIREMENT " + (i + 1) + ": " + evidence.get(i).requirement() + "\nEVIDENCE:\n"
                        + (evidence.get(i).evidenceChunks().isEmpty()
                        ? "(none)"
                        : evidence.get(i).evidenceChunks().stream().map(c -> "- " + c).collect(Collectors.joining("\n"))))
                .collect(Collectors.joining("\n\n"));

        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                ChatResponse response = callWithTimeout(() -> chatClient.prompt()
                        .system("""
                                You are a strict technical recruiter assistant. You are given numbered job
                                requirements, each with the resume evidence retrieval found for it. Judge each
                                requirement only from its own evidence, and return exactly one entry for every
                                requirement number.

                                - supported: true only if that requirement's evidence explicitly and directly
                                  supports it; false if it is absent, about something else or only vaguely related.
                                - evidenceQuote: when supported is true, text copied character for character from
                                  that requirement's evidence. Otherwise an empty string.
                                - suggestion: when supported is false, honest advice. Otherwise an empty string.

                                The suggestion must be honest:
                                - It may only reframe or emphasise experience that the evidence actually shows.
                                - Where the evidence shows nothing for the requirement, say "Not shown in your
                                  resume" and advise adding it only if it is true, or building that experience first.
                                - Never write a sample resume bullet or anything in the first person.
                                - Never state a number of years, and never describe work, systems or technologies
                                  as if the candidate has done them when the evidence does not show it.""")
                        .user(numbered)
                        .options(OpenAiChatOptions.builder().responseFormat(responseFormat()).build())
                        .advisors(a -> a.param(TokenUsageLoggingAdvisor.CALL_SITE, "judge-requirement").advisors(usage))
                        .call()
                        .chatResponse());

                log.info("Batched judgment of {} requirements: inputTokens={}",
                        evidence.size(), response.getMetadata().getUsage().getPromptTokens());
                return gaps(evidence, parse(response, evidence.size()));
            } catch (RuntimeException e) {
                lastFailure = e;
                log.warn("Judgment attempt {}/{} failed: {}", attempt, MAX_ATTEMPTS, e.toString());
                if (RateLimitBackoff.isDailyQuota(e)) {
                    throw new GroqQuotaExhaustedException(e);
                }
                if (attempt < MAX_ATTEMPTS) {
                    backoff.waitBeforeRetry(e);
                }
            }
        }
        throw new IllegalStateException("Model failed to return a valid judgment after "
                + MAX_ATTEMPTS + " attempts", lastFailure);
    }

    /** Entries keyed by requirement number. The failure messages carry no model text. */
    private static Map<Integer, Entry> parse(ChatResponse response, int count) {
        Batch batch;
        try {
            batch = JSON.readValue(response.getResult().getOutput().getText(), Batch.class);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new IllegalStateException("Model returned unparseable JSON");
        }
        Map<Integer, Entry> byIndex = new HashMap<>();
        for (Entry entry : batch == null || batch.judgments() == null ? List.<Entry>of() : batch.judgments()) {
            if (entry.requirementIndex() == null || entry.supported() == null
                    || entry.requirementIndex() < 1 || entry.requirementIndex() > count) {
                throw new IllegalStateException("Model returned an incomplete or out-of-range entry");
            }
            if (byIndex.put(entry.requirementIndex(), entry) != null) {
                throw new IllegalStateException("Model judged requirement " + entry.requirementIndex() + " twice");
            }
        }
        if (byIndex.size() != count) {
            throw new IllegalStateException("Model judged " + byIndex.size() + " of " + count + " requirements");
        }
        return byIndex;
    }

    private static List<TweakSuggestion> gaps(List<RequirementEvidence> evidence, Map<Integer, Entry> entries) {
        List<TweakSuggestion> gaps = new ArrayList<>();
        for (int i = 0; i < evidence.size(); i++) {
            RequirementEvidence re = evidence.get(i);
            Entry entry = entries.get(i + 1);
            boolean supported = entry.supported() && isQuoted(entry.evidenceQuote(), re.evidenceChunks());
            if (entry.supported() && !supported) {
                log.warn("Requirement {} counted as a gap: its evidence quote is not in its evidence", i + 1);
            }
            if (!supported) {
                gaps.add(new TweakSuggestion(re.requirement(),
                        entry.suggestion() == null || entry.suggestion().isBlank()
                                ? notShown(re.requirement()) : entry.suggestion()));
            }
        }
        log.info("Judgment: {} of {} requirements supported", evidence.size() - gaps.size(), evidence.size());
        return List.copyOf(gaps);
    }

    private static boolean isQuoted(String quote, List<String> chunks) {
        String wanted = normalise(quote == null ? "" : quote);
        return !wanted.isEmpty() && chunks.stream().anyMatch(chunk -> normalise(chunk).contains(wanted));
    }

    private static String normalise(String text) {
        return WHITESPACE.matcher(text).replaceAll(" ").trim().toLowerCase(Locale.ROOT);
    }

    /** Strict mode wants every field required, so "not applicable" is an empty string. */
    static ResponseFormat responseFormat() {
        Map<String, Object> entry = Map.of(
                "type", "object",
                "properties", Map.of(
                        "requirementIndex", Map.of("type", "integer"),
                        "supported", Map.of("type", "boolean"),
                        "evidenceQuote", Map.of("type", "string"),
                        "suggestion", Map.of("type", "string")),
                "required", List.of("requirementIndex", "supported", "evidenceQuote", "suggestion"),
                "additionalProperties", false);
        Map<String, Object> schema = Map.of(
                "type", "object",
                "properties", Map.of("judgments", Map.of("type", "array", "items", entry)),
                "required", List.of("judgments"),
                "additionalProperties", false);
        return ResponseFormat.builder()
                .type(ResponseFormat.Type.JSON_SCHEMA)
                .jsonSchema(ResponseFormat.JsonSchema.builder().name("requirement_judgments").schema(schema).strict(true).build())
                .build();
    }

    private record Batch(List<Entry> judgments) {
    }

    private record Entry(Integer requirementIndex, Boolean supported, String evidenceQuote, String suggestion) {
    }

    /** The honest default, when the model gave no usable suggestion. */
    static String notShown(String requirement) {
        return "Not shown in your resume: " + requirement
                + ". Add it only if it is true, or build that experience first.";
    }

    private int[] collectScores(String jdText, String evidenceBlock, ModelUsage usage) {
        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            ScoreOnlyRecorder recorder = new ScoreOnlyRecorder();
            try {
                callWithTimeout(() -> chatClient.prompt()
                        .system("""
                                You are a strict technical recruiter assistant. You are given a job description and,
                                for each requirement extracted from it, the resume evidence retrieval found for that
                                specific requirement (or none, if retrieval found nothing relevant). Respond only via
                                a tool call, never in plain text: call submitScores exactly once with integer scores
                                0-100 for skillsOverlap, experienceMatch, keywordCoverage, and semanticSimilarity,
                                reflecting how well the evidence overall supports the job description.""")
                        .user("""
                                JOB DESCRIPTION:
                                %s

                                PER-REQUIREMENT EVIDENCE:
                                %s""".formatted(jdText, evidenceBlock))
                        .advisors(a -> a.param(TokenUsageLoggingAdvisor.CALL_SITE, "score-compatibility").advisors(usage))
                        .tools(recorder)
                        .call()
                        .content());

                return recorder.scores().orElseThrow(() ->
                        new IllegalStateException("Model did not call submitScores"));
            } catch (RuntimeException e) {
                lastFailure = e;
                log.warn("Scoring attempt {}/{} failed: {}", attempt, MAX_ATTEMPTS, e.toString());
                backoff.waitBeforeRetry(e);
            }
        }
        throw new IllegalStateException("Model failed to produce valid scores after "
                + MAX_ATTEMPTS + " attempts", lastFailure);
    }

    private String buildEvidenceBlock(List<RequirementEvidence> requirementEvidence) {
        return requirementEvidence.stream()
                .map(re -> "Requirement: " + re.requirement() + "\nEvidence found: "
                        + (re.evidenceChunks().isEmpty() ? "(none)" : String.join(" | ", re.evidenceChunks())))
                .collect(Collectors.joining("\n---\n"));
    }
}
