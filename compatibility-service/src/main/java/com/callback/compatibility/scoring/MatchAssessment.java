package com.callback.compatibility.scoring;

import com.callback.compatibility.model.MatchVerdict;

/**
 * The overall score and verdict for a set of scores. Computed when an analysis is read, never
 * stored, so a change to a threshold applies to old analyses too. Both are null if any score is.
 */
public record MatchAssessment(Integer overallScore, MatchVerdict verdict) {

    static final int STRONG_MIN_OVERALL = 75;
    static final int AVERAGE_MIN_OVERALL = 50;
    /** Below this skills overlap the verdict is LOW, whatever the overall score says. */
    static final int MIN_SKILLS_OVERLAP = 40;

    public static final MatchAssessment NONE = new MatchAssessment(null, null);

    public static MatchAssessment of(Integer skillsOverlap, Integer experienceMatch,
                                     Integer keywordCoverage, Integer semanticSimilarity) {
        if (skillsOverlap == null || experienceMatch == null
                || keywordCoverage == null || semanticSimilarity == null) {
            return NONE;
        }
        int overall = (int) Math.round(
                (skillsOverlap + experienceMatch + keywordCoverage + semanticSimilarity) / 4.0);
        return new MatchAssessment(overall, verdictFor(overall, skillsOverlap));
    }

    private static MatchVerdict verdictFor(int overall, int skillsOverlap) {
        if (skillsOverlap < MIN_SKILLS_OVERLAP || overall < AVERAGE_MIN_OVERALL) {
            return MatchVerdict.LOW;
        }
        return overall >= STRONG_MIN_OVERALL ? MatchVerdict.STRONG : MatchVerdict.AVERAGE;
    }
}
