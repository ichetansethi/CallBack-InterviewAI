// The one place that talks to the gateway over HTTP. Shapes and status codes: docs/API_CONTRACT.md.

import { analysisFixtures, exampleGeneration, exampleHistory, USE_FIXTURES } from './fixtures';
import { endSession, getToken } from './session';

export const API_BASE = process.env.NEXT_PUBLIC_API_BASE ?? 'http://localhost:8080';

export class ApiError extends Error {
  /** 0 means no response at all: the server is down, or CORS refused the request. */
  constructor(readonly status: number) {
    super(`Request failed with status ${status}`);
  }
}

type Options = {
  method?: 'GET' | 'POST';
  /** Plain objects are sent as JSON, FormData as multipart. */
  body?: object | FormData;
  /** Set to false for register and login, where a 401 is not an expired session. */
  auth?: boolean;
};

async function send(path: string, { method = 'GET', body, auth = true }: Options): Promise<Response> {
  const headers: Record<string, string> = {};
  const token = auth ? getToken() : null;
  if (token) headers.Authorization = `Bearer ${token}`;
  const isForm = body instanceof FormData;
  if (body && !isForm) headers['Content-Type'] = 'application/json';

  let response: Response;
  try {
    response = await fetch(`${API_BASE}${path}`, {
      method,
      headers,
      body: isForm ? body : body && JSON.stringify(body),
    });
  } catch {
    throw new ApiError(0);
  }

  // Only end the session if the refused token is still the current one.
  if (response.status === 401 && auth && token === getToken()) endSession();
  if (!response.ok) throw new ApiError(response.status);
  return response;
}

export async function requestJson<T>(path: string, options: Options = {}): Promise<T> {
  return (await send(path, options)).json() as Promise<T>;
}

export async function requestText(path: string, options: Options = {}): Promise<string> {
  return (await send(path, options)).text();
}

export type Credentials = { email: string; password: string };

export const auth = {
  register: (body: Credentials) =>
    requestJson<{ id: string; email: string; createdAt: string }>('/auth/register', { method: 'POST', body, auth: false }),
  login: (body: Credentials) =>
    requestJson<{ token: string; expiresAt: string }>('/auth/login', { method: 'POST', body, auth: false }),
  me: () => requestText('/auth/me'),
};

export type JobDescription = { id: string; role: string; company: string | null; createdAt: string };
export type NewJobDescription = { role: string; company: string | null; rawText: string };

export const jobDescriptions = {
  list: () => requestJson<JobDescription[]>('/jd'),
  create: (body: NewJobDescription) => requestJson<JobDescription>('/jd', { method: 'POST', body }),
};

export type Resume = { id: string; originalFilename: string; contentType: string; fileSizeBytes: number; uploadedAt: string };

export const resumes = {
  list: () => requestJson<Resume[]>('/resumes'),
  upload: (file: File) => {
    const body = new FormData();
    body.append('file', file);
    return requestJson<Resume>('/resumes', { method: 'POST', body });
  },
  /** The text extracted at upload. Empty when nothing could be read. */
  text: (id: string) => requestText(`/resumes/${id}/text`),
};

export type Analysis = {
  id: string;
  jdId: string;
  resumeId: string;
  status: 'PENDING' | 'IN_PROGRESS' | 'COMPLETED' | 'FAILED';
  failureReason: string | null;
  /** Scores and suggestions are null until COMPLETED. An empty list means no gaps. */
  skillsOverlap: number | null;
  experienceMatch: number | null;
  keywordCoverage: number | null;
  semanticSimilarity: number | null;
  /** Both computed by the server. Null until COMPLETED. Never work them out here. */
  overallScore: number | null;
  verdict: 'STRONG' | 'AVERAGE' | 'LOW' | null;
  suggestions: { jdRequirement: string; suggestion: string }[] | null;
  createdAt: string;
  completedAt: string | null;
};

export type AnalysisApi = {
  start: (body: { jdId: string; resumeId: string }) => Promise<{ analysisId: string; status: Analysis['status'] }>;
  get: (id: string) => Promise<Analysis>;
};

const liveAnalyses: AnalysisApi = {
  start: (body) => requestJson('/compatibility/analyze', { method: 'POST', body }),
  get: (id) => requestJson(`/compatibility/${encodeURIComponent(id)}`),
};

export const analyses = USE_FIXTURES ? analysisFixtures : liveAnalyses;

export type Question = { category: string; questionText: string; rationale: string };
export type QuestionSet = { id: string; jdId: string; createdAt: string; questions: Question[] };

export type QuestionApi = {
  list: () => Promise<QuestionSet[]>;
  get: (id: string) => Promise<QuestionSet>;
  /** Calls the model and holds the request open for a few seconds. */
  generate: (body: { jdId: string; compatibilityAnalysisId?: string }) => Promise<QuestionSet>;
};

const liveQuestionSets: QuestionApi = {
  list: () => requestJson('/questions'),
  get: (id) => requestJson(`/questions/${encodeURIComponent(id)}`),
  generate: (body) => requestJson('/questions/generate', { method: 'POST', body }),
};

export const questionSets = USE_FIXTURES ? exampleGeneration(liveQuestionSets) : liveQuestionSets;

export type SessionSummary = { id: string; questionSetId: string; status: string; startedAt: string; endedAt: string };

export type Session = SessionSummary & {
  /** Candidate text is raw speech-to-text output, with stray spaces and newlines. */
  transcript: { turnIndex: number; speaker: 'CANDIDATE' | 'COACH'; text: string; questionRationale: string | null }[];
  /** Null while being written, and for good if that fails. Scores are 1 to 10. */
  feedback: {
    overallSummary: string;
    clarityScore: number;
    structureScore: number;
    technicalDepthScore: number;
    createdAt: string;
    perQuestion: { questionText: string; feedbackText: string }[];
  } | null;
};

export type SessionApi = {
  list: () => Promise<SessionSummary[]>;
  get: (id: string) => Promise<Session>;
};

const liveSessions: SessionApi = {
  list: () => requestJson('/sessions'),
  get: (id) => requestJson(`/sessions/${encodeURIComponent(id)}`),
};

export const sessions = USE_FIXTURES ? exampleHistory(liveSessions) : liveSessions;
