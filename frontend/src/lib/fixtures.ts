// Example data for the endpoints that call the model, for while the Groq daily quota is exhausted.
// Copied from docs/API_CONTRACT.md. To remove: delete this file and follow the type errors.

import type { Analysis, AnalysisApi } from './api';

/** THE SWITCH. Set to false to call the real backend. */
export const USE_FIXTURES = true;

const completed = {
  status: 'COMPLETED',
  failureReason: null,
  skillsOverlap: 80,
  experienceMatch: 85,
  keywordCoverage: 70,
  semanticSimilarity: 75,
  suggestions: [
    {
      jdRequirement: 'Spring Boot microservices',
      suggestion: 'Add a specific bullet point describing experience designing, developing, and deploying Spring Boot microservices (e.g., …).',
    },
    {
      jdRequirement: 'PostgreSQL query tuning',
      suggestion: 'Add a bullet point in the experience section describing specific PostgreSQL query tuning work, …',
    },
  ],
} satisfies Partial<Analysis>;

const unscored = {
  failureReason: null,
  skillsOverlap: null,
  experienceMatch: null,
  keywordCoverage: null,
  semanticSimilarity: null,
  suggestions: null,
  completedAt: null,
};

/** Open /compatibility/example-failed to see the failed state. */
export const analysisFixtures: AnalysisApi = {
  // The id carries the start time, so a reload picks up where the pretend run had got to.
  start: async () => ({ analysisId: `example-${Date.now()}`, status: 'PENDING' }),
  get: async (id) => {
    const started = Number(id.replace('example-', '')) || 0;
    const base = { id, jdId: 'example-jd', resumeId: 'example-resume', createdAt: new Date(started || Date.now()).toISOString() };
    if (id === 'example-failed') {
      return {
        ...base,
        ...unscored,
        status: 'FAILED',
        failureReason: 'The embedding service returned an error or could not be reached; submit the analysis again later',
        completedAt: base.createdAt,
      };
    }
    const elapsed = Date.now() - started;
    if (elapsed < 4000) return { ...base, ...unscored, status: 'PENDING' };
    if (elapsed < 12000) return { ...base, ...unscored, status: 'IN_PROGRESS' };
    return { ...base, ...completed, completedAt: new Date(started + 12000).toISOString() };
  },
};
