// Example data for the endpoints that call the model, for while the Groq daily quota is exhausted.
// Copied from docs/API_CONTRACT.md. To remove: delete this file and follow the type errors.

import type { Analysis, AnalysisApi, QuestionApi, QuestionSet, Session, SessionApi } from './api';
import { getUser } from './session';

/** THE SWITCH. Set to false to call the real backend. */
export const USE_FIXTURES = false;

const completed = {
  status: 'COMPLETED',
  failureReason: null,
  skillsOverlap: 85,
  experienceMatch: 85,
  keywordCoverage: 75,
  semanticSimilarity: 80,
  overallScore: 81,
  verdict: 'STRONG',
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
  overallScore: null,
  verdict: null,
  suggestions: null,
  completedAt: null,
};

// The other two verdicts, with values as the server would send them.
const otherVerdicts: Record<string, Partial<Analysis>> = {
  'example-average': {
    ...completed,
    skillsOverlap: 65,
    experienceMatch: 60,
    keywordCoverage: 55,
    semanticSimilarity: 60,
    overallScore: 60,
    verdict: 'AVERAGE',
  },
  'example-low': {
    ...completed,
    skillsOverlap: 30,
    experienceMatch: 55,
    keywordCoverage: 45,
    semanticSimilarity: 50,
    overallScore: 45,
    verdict: 'LOW',
    suggestions: [
      ...completed.suggestions,
      { jdRequirement: 'Kubernetes in production', suggestion: 'Describe any service you have run on Kubernetes, …' },
      { jdRequirement: 'On-call ownership', suggestion: 'Add your on-call experience and an incident you resolved, …' },
    ],
  },
};

/** Open /compatibility/example-failed, example-average or example-low to see those states. */
export const analysisFixtures: AnalysisApi = {
  // The id carries the start time, so a reload picks up where the pretend run had got to.
  start: async () => ({ analysisId: `example-${Date.now()}`, status: 'PENDING' }),
  get: async (id) => {
    const started = Number(id.replace('example-', '')) || 0;
    const base = { id, jdId: 'example-jd', resumeId: 'example-resume', createdAt: new Date(started || Date.now()).toISOString() };
    if (otherVerdicts[id]) {
      return { ...base, ...unscored, ...completed, ...otherVerdicts[id], completedAt: base.createdAt } as Analysis;
    }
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

// The example interview's feedback "arrives" a few seconds after first opening it, to show the waiting state.
let firstOpened = 0;

function exampleSession(id: string): Session {
  // Open /history/example-no-feedback to see feedback that never arrived.
  const never = id === 'example-no-feedback';
  firstOpened ||= Date.now();
  const endedAt = new Date(never ? firstOpened - 3600_000 : firstOpened).toISOString();
  return {
    id,
    questionSetId: 'example-set',
    status: 'COMPLETED',
    startedAt: endedAt,
    endedAt,
    transcript: [
      { turnIndex: 0, speaker: 'CANDIDATE', text: " Hi, I'm ready to start.\n", questionRationale: null },
      {
        turnIndex: 1,
        speaker: 'COACH',
        text: 'Hello, thank you for joining us. Could you walk us through the architecture of a Spring Boot microservice you built …?',
        questionRationale: 'The JD requires 5+ years of Java and Spring Boot microservices experience. …',
      },
      { turnIndex: 2, speaker: 'CANDIDATE', text: ' Actually, I need to stop the interview now, please end it here, I have nothing more to\n add.\n', questionRationale: null },
      { turnIndex: 3, speaker: 'COACH', text: 'Thank you for your time. We’ll be in touch soon. Have a great day!', questionRationale: null },
    ],
    feedback:
      never || Date.now() - firstOpened < 8000
        ? null
        : {
            overallSummary: 'The candidate terminated the interview before answering the technical question, …',
            clarityScore: 2,
            structureScore: 1,
            technicalDepthScore: 1,
            createdAt: new Date().toISOString(),
            perQuestion: [
              {
                questionText: 'Could you walk us through the architecture of a Spring Boot microservice …?',
                feedbackText: 'The candidate responded only with a request to end the interview, …',
              },
            ],
          },
  };
}

/** The history calls stay real, with one example interview mixed into the list. */
export function exampleHistory(live: SessionApi): SessionApi {
  return {
    list: async () => {
      const { id, questionSetId, status, startedAt, endedAt } = exampleSession('example-session');
      return [{ id, questionSetId, status, startedAt, endedAt }, ...(await live.list())];
    },
    get: async (id) => (id.startsWith('example-') ? exampleSession(id) : live.get(id)),
  };
}
