// Example data for the endpoints that call the model, for while the Groq daily quota is exhausted.
// Copied from docs/API_CONTRACT.md. To remove: delete this file and follow the type errors.

import type { Analysis, AnalysisApi, QuestionApi, QuestionSet } from './api';
import { getUser } from './session';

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

const questions = [
  {
    category: 'technical',
    questionText: 'Can you walk us through the architecture of a Spring Boot microservice you built, …?',
    rationale: 'The JD requires 5+ years of Java and Spring Boot microservices experience. …',
  },
  {
    category: 'behavioral',
    questionText: 'Tell me about a time you were on-call and had to respond to a critical production alert. …',
    rationale: 'On-call experience with Prometheus/Grafana alerting is required and noted as a resume gap. …',
  },
  {
    category: 'role-specific',
    questionText: 'What strategy would you use to design versioned REST APIs for a payment platform …?',
    rationale: 'REST API versioning is a specific JD requirement and a noted gap. …',
  },
];

const setsKey = () => `callback.questionSets.example.${getUser()}`;

function exampleSets(): QuestionSet[] {
  try {
    const stored = JSON.parse(localStorage.getItem(setsKey()) ?? '[]') as Omit<QuestionSet, 'questions'>[];
    return stored.map((set) => ({ ...set, questions }));
  } catch {
    return [];
  }
}

/** Only generating calls the model. Listing and reading stay real, with the example sets mixed in. */
export function exampleGeneration(live: QuestionApi): QuestionApi {
  return {
    list: async () => [...exampleSets(), ...(await live.list())],
    get: async (id) => {
      if (!id.startsWith('example-')) return live.get(id);
      const set = exampleSets().find((s) => s.id === id);
      if (!set) throw new Error('No such example set');
      return set;
    },
    generate: async ({ jdId }) => {
      await new Promise((resolve) => setTimeout(resolve, 4500));
      const set = { id: `example-${Date.now()}`, jdId, createdAt: new Date().toISOString() };
      const stored = exampleSets().map(({ id, jdId, createdAt }) => ({ id, jdId, createdAt }));
      localStorage.setItem(setsKey(), JSON.stringify([set, ...stored].slice(0, 20)));
      return { ...set, questions };
    },
  };
}
