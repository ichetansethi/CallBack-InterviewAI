package com.callback.compatibility.scoring;

import com.callback.compatibility.scoring.SuggestionGuard.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SuggestionGuardTest {

    private static final String RESUME = """
            Software developer with 3 years of experience building Java web applications.
            Built a Spring Boot inventory application. Wrote SQL queries in PostgreSQL. REST APIs, JUnit.""";

    @ParameterizedTest
    @ValueSource(strings = {
            "Add details showing at least 5 years of backend development using Java.",
            "Mention your 5+ years with Java.",
            "Show five or more years of backend work.",
            "State that you have a minimum of 4 yrs in the role.",
            "Highlight 6 years of backend experience.",
    })
    void dropsClaimsOfYears(String suggestion) {
        assertThat(SuggestionGuard.rejectionReason(suggestion, RESUME)).contains(Reason.YEARS_CLAIM);
    }

    // The first two are from a live run on 2027-01-01.
    @ParameterizedTest
    @ValueSource(strings = {
            "Include a project, e.g., \"Designed a microservice-based system using Spring Boot, Docker, and Kubernetes.\"",
            "Add a bullet, e.g., “Implemented event‑driven microservices using Apache Kafka.”",
            "Add a line such as: I have used Redis for caching.",
            "For example, Built CI/CD pipelines with Jenkins.",
            "• Integrated Stripe to process payments.",
            "We deployed services to k8s.",
    })
    void dropsFirstPersonClaimsOfWhatTheResumeDoesNotMention(String suggestion) {
        assertThat(SuggestionGuard.rejectionReason(suggestion, RESUME)).contains(Reason.UNEVIDENCED_CLAIM);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Not shown in your resume: Apache Kafka. Add it only if it is true, or build it first.",
            "Lead with your Spring Boot inventory application and name the REST APIs it exposes.",
            "Reword it as \"Built a Spring Boot inventory application backed by PostgreSQL\".",
            "Your resume shows 3 years of experience; put that in the summary.",
            "Docker is not shown in your resume. Consider containerising your inventory application.",
            "Describe the I/O and CI/CD work only if you did it.",
            "",
    })
    void keepsHonestSuggestions(String suggestion) {
        assertThat(SuggestionGuard.rejectionReason(suggestion, RESUME)).isEmpty();
    }

    @Test
    void aTechnologyTheResumeMentionsUnderAnotherNameCounts() {
        assertThat(SuggestionGuard.rejectionReason("Deployed services to k8s.", "Ran workloads on Kubernetes.")).isEmpty();
    }

    @Test
    void filterReplacesOnlyTheRejectedTextSoEveryGapStaysInOrder() {
        TweakSuggestion first = new TweakSuggestion("Kafka", "Not shown in your resume.");
        TweakSuggestion invented = new TweakSuggestion("Redis", "Used Redis to cache reads.");
        TweakSuggestion last = new TweakSuggestion("REST", "Name your REST APIs.");

        assertThat(SuggestionGuard.filter(List.of(first, invented, last), RESUME, UUID.randomUUID()))
                .containsExactly(first, new TweakSuggestion("Redis",
                        "Not shown in your resume: Redis. Add it only if it is true, or build that experience first."), last);
        assertThat(SuggestionGuard.filter(List.of(), RESUME, UUID.randomUUID())).isEmpty();
    }
}
