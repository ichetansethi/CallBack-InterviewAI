'use client';

import { useMutation, useQuery } from '@tanstack/react-query';
import { useRouter } from 'next/navigation';
import { analyses, ApiError, jobDescriptions, questionSets, resumes } from '@/lib/api';
import { rememberAnalysis } from '@/lib/analysisHistory';
import { errorMessage } from '@/lib/errors';
import { USE_FIXTURES } from '@/lib/fixtures';

/** Starting and retrying are the same thing: a new POST, then watch the new analysis. */
export function useStartAnalysis() {
  const router = useRouter();
  return useMutation({
    mutationFn: analyses.start,
    onSuccess: ({ analysisId }, { jdId, resumeId }) => {
      rememberAnalysis({ id: analysisId, jdId, resumeId, startedAt: new Date().toISOString() });
      router.push(`/compatibility/${analysisId}`);
    },
  });
}

export function startFailure(error: unknown): string {
  const status = error instanceof ApiError ? error.status : -1;
  if (status === 404) return 'That job description or resume could not be found.';
  if (status === 502 || status === 503) return 'The analysis could not be queued. Try again in a few minutes.';
  return errorMessage(error);
}

/** Turns the ids an analysis holds into names a person recognises. */
export function useDocumentNames() {
  const jds = useQuery({ queryKey: ['jd'], queryFn: jobDescriptions.list });
  const files = useQuery({ queryKey: ['resumes'], queryFn: resumes.list });
  return (jdId: string, resumeId: string) => {
    const jd = jds.data?.find((j) => j.id === jdId);
    const resume = files.data?.find((r) => r.id === resumeId);
    return [jd && [jd.role, jd.company].filter(Boolean).join(', '), resume?.originalFilename].filter(Boolean).join(' · ');
  };
}

export function ExampleDataBanner() {
  if (!USE_FIXTURES) return null;
  return (
    <p className="mt-4 border border-amber px-3 py-2 text-sm">
      Example data. The model is not being called, so these results are not about your documents.
    </p>
  );
}

export function useJdName() {
  const jds = useQuery({ queryKey: ['jd'], queryFn: jobDescriptions.list });
  return (jdId: string) => {
    const jd = jds.data?.find((j) => j.id === jdId);
    return jd ? [jd.role, jd.company].filter(Boolean).join(', ') : '';
  };
}

/** Names an interview by the job its question set was written for. */
export function useSessionName() {
  const sets = useQuery({ queryKey: ['questions'], queryFn: questionSets.list });
  const jdName = useJdName();
  return (questionSetId: string) => {
    if (questionSetId === 'example-set') return 'Example interview';
    const set = sets.data?.find((s) => s.id === questionSetId);
    return (set && jdName(set.jdId)) || 'Interview';
  };
}
