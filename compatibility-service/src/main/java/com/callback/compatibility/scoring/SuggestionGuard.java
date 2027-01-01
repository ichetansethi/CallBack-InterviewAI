package com.callback.compatibility.scoring;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Deterministic backstop for the suggestion prompt: drops a suggestion that would have the
 * candidate claim something their resume does not show, and puts the plain "not shown" text in its
 * place so the gap stays listed. No model calls.
 *
 * <p>Two rules: a claim of years ("at least N years", "N+ years", or "N years of experience" with a
 * number the resume does not state), and a claim written as the candidate's own work (first person,
 * or a sample bullet opening with a past-tense verb) naming a technology the resume does not
 * mention. Technologies are matched against a fixed list, so one that is not listed gets through.
 */
public final class SuggestionGuard {

    enum Reason { YEARS_CLAIM, UNEVIDENCED_CLAIM }

    private static final Logger log = LoggerFactory.getLogger(SuggestionGuard.class);

    private static final List<String> NUMBER_WORDS = List.of("one", "two", "three", "four", "five", "six",
            "seven", "eight", "nine", "ten", "eleven", "twelve");
    private static final String NUMBER = "(\\d+|" + String.join("|", NUMBER_WORDS) + ")";
    private static final String YEARS = "[\\s-]*(?:years?|yrs?)\\b";

    private static final Pattern MINIMUM_YEARS = pattern(
            "\\b(?:at least|minimum(?: of)?|no less than|more than|over)\\s+" + NUMBER + "\\+?" + YEARS
                    + "|\\b" + NUMBER + "[\\s-]*(?:\\+|plus\\b|or more\\b)" + YEARS);
    private static final Pattern YEARS_OF_EXPERIENCE = pattern(
            "\\b" + NUMBER + YEARS + "['’]?\\s+(?:of\\s+)?(?:[\\w-]+\\s+){0,4}?experience\\b");

    private static final String PAST_VERB = "(?:Designed|Built|Implemented|Developed|Led|Deployed|Created|"
            + "Maintained|Migrated|Optimi[sz]ed|Integrated|Configured|Managed|Automated|Architected|Delivered|"
            + "Wrote|Used|Set up|Containeri[sz]ed|Mentored|Reduced|Improved|Introduced|Established)";
    private static final Pattern SAMPLE_BULLET = Pattern.compile("^[\\s\\-•*\"“‘']*" + PAST_VERB + "\\b");
    // Case-sensitive "I": "I/O" and "CI/CD" are not a first person.
    private static final Pattern FIRST_PERSON = Pattern.compile(
            "\\bI(?:\\s|['’](?:ve|m)\\b)|^[\\s\\-•*\"“‘']*(?:My|We|Our)\\b");
    private static final Pattern QUOTED = Pattern.compile("\"([^\"]+)\"|“([^”]+)”|‘([^’]+)’");
    private static final Pattern CLAUSE_BREAK = Pattern.compile(
            "(?<=[.!?])\\s+|[\\n;:]|\\be\\.g\\.,?|(?i:\\bfor example),?");

    private static final List<Pattern> TECHNOLOGIES = Stream.of(
            "kafka", "rabbitmq", "message (?:broker|queue)s?", "event[- ]driven", "micro-?services?", "redis",
            "cach(?:e|ing)", "rate[- ]limit(?:s|ing)?", "docker|containeri[sz](?:ed|ation)", "kubernetes|k8s", "helm",
            "ci ?/ ?cd|continuous (?:integration|delivery|deployment)", "jenkins", "github actions", "gitlab",
            "aws", "azure", "gcp|google cloud", "terraform", "ansible", "oauth ?2?(?:\\.0)?", "jwt", "spring security",
            "spring boot", "java 17", "java 21", "postgres(?:ql)?", "mysql", "mongodb", "elasticsearch", "graphql",
            "grpc", "payments?", "fintech", "stripe", "paypal", "distributed systems?")
            .map(alias -> pattern("(?<![A-Za-z0-9])(?:" + alias + ")(?![A-Za-z0-9])"))
            .toList();

    private SuggestionGuard() {
    }

    public static List<TweakSuggestion> filter(List<TweakSuggestion> suggestions, String resumeText, UUID resumeId) {
        List<TweakSuggestion> kept = new ArrayList<>();
        for (int i = 0; i < suggestions.size(); i++) {
            TweakSuggestion suggestion = suggestions.get(i);
            Optional<Reason> reason = rejectionReason(suggestion.suggestion(), resumeText);
            if (reason.isPresent()) {
                // Ids and numbers only: neither the suggestion nor the resume is logged.
                log.warn("Dropped suggestion {} of {} for resume {}: {}", i + 1, suggestions.size(), resumeId, reason.get());
                kept.add(new TweakSuggestion(suggestion.jdRequirement(),
                        CompatibilityScorer.notShown(suggestion.jdRequirement())));
            } else {
                kept.add(suggestion);
            }
        }
        return List.copyOf(kept);
    }

    static Optional<Reason> rejectionReason(String suggestion, String resumeText) {
        if (claimsYears(suggestion, resumeText)) {
            return Optional.of(Reason.YEARS_CLAIM);
        }
        boolean unevidenced = claims(suggestion).anyMatch(claim -> TECHNOLOGIES.stream()
                .anyMatch(tech -> tech.matcher(claim).find() && !tech.matcher(resumeText).find()));
        return unevidenced ? Optional.of(Reason.UNEVIDENCED_CLAIM) : Optional.empty();
    }

    private static boolean claimsYears(String suggestion, String resumeText) {
        if (MINIMUM_YEARS.matcher(suggestion).find()) {
            return true;
        }
        Matcher plain = YEARS_OF_EXPERIENCE.matcher(suggestion);
        while (plain.find()) {
            String stated = plain.group(1).toLowerCase();
            int word = NUMBER_WORDS.indexOf(stated);
            String digits = word >= 0 ? String.valueOf(word + 1) : stated;
            if (!pattern("\\b" + digits + "\\+?" + YEARS).matcher(resumeText).find()) {
                return true;
            }
        }
        return false;
    }

    /** The parts of a suggestion written as the candidate's own work. */
    private static Stream<String> claims(String suggestion) {
        Stream<String> quoted = QUOTED.matcher(suggestion).results()
                .map(m -> Stream.of(m.group(1), m.group(2), m.group(3)).filter(g -> g != null).findFirst().orElseThrow());
        return Stream.concat(quoted, CLAUSE_BREAK.splitAsStream(suggestion))
                .filter(part -> SAMPLE_BULLET.matcher(part).find() || FIRST_PERSON.matcher(part).find());
    }

    private static Pattern pattern(String regex) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
    }
}
