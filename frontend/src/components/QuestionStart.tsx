'use client';

import { useMutation, useQueries, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { useLayoutEffect, useState } from 'react';
import { analyses, ApiError, jobDescriptions, questionSets } from '@/lib/api';
import { useAnalysisHistory } from '@/lib/analysisHistory';
import { errorMessage } from '@/lib/errors';
import { USE_FIXTURES } from '@/lib/fixtures';
import { formatDate, newestFirst } from '@/lib/format';
import { useJdName } from './analysisShared';
import { Button, Loading, Notice, QueryState, Select } from './ui';

function generateFailure(error: unknown): string {
  const status = error instanceof ApiError ? error.status : -1;
  if (status === 404) return 'That job description or analysis could not be found.';
  if (status === 409) return 'That analysis is not finished. Wait for it, or run a new one.';
  if (status === 503) return 'The model’s daily limit is used up. Try again tomorrow.';
  if (status === 500) return 'The model did not return usable questions. Try again.';
  return errorMessage(error);
}

/** The newest completed analysis of this job description that this browser knows about. */
function useCompletedAnalysis(jdId: string) {
  const recent = useAnalysisHistory().filter((a) => a.jdId === jdId).slice(0, 3);
  const results = useQueries({
    queries: recent.map((a) => ({ queryKey: ['analysis', a.id], queryFn: () => analyses.get(a.id) })),
  });
  return {
    checking: results.some((r) => r.isPending),
    id: recent.find((_, i) => results[i].data?.status === 'COMPLETED')?.id,
  };
}

export function QuestionStart() {
  const jds = useQuery({ queryKey: ['jd'], queryFn: jobDescriptions.list });
  const sets = useQuery({ queryKey: ['questions'], queryFn: questionSets.list });
  const jdName = useJdName();

  return (
    <>
      <h1 className="font-serif text-3xl">Questions</h1>
      <p className="mt-2 text-graphite">What the interviewer will ask, and why.</p>
      {USE_FIXTURES && (
        <p className="mt-4 border border-amber px-3 py-2 text-sm">
          New sets are example data: the model is not being called. Sets you generated earlier are real.
        </p>
      )}

      <div className="mt-8">
        <QueryState query={jds}>
          {(jdList) =>
            jdList.length === 0 ? (
              <p>
                You need a job description first.{' '}
                <Link href="/documents" className="text-ink underline underline-offset-4">Add one in Documents</Link>.
              </p>
            ) : (
              <GenerateForm jds={newestFirst(jdList, (j) => j.createdAt)} />
            )
          }
        </QueryState>
      </div>

      <section className="mt-10">
        <h2 className="font-serif text-2xl">Your question sets</h2>
        <div className="mt-3">
          <QueryState query={sets}>
            {(items) =>
              items.length === 0 ? (
                <p className="text-graphite">None yet.</p>
              ) : (
                <ul>
                  {newestFirst(items, (s) => s.createdAt).map((s) => (
                    <li key={s.id} className="flex justify-between gap-4 border-t border-graphite/40 py-3">
                      <Link href={`/questions/${s.id}`} className="min-w-0 break-words text-ink underline underline-offset-4">
                        {jdName(s.jdId) || 'Question set'}
                        <span className="text-graphite"> · {s.questions.length} questions{s.id.startsWith('example-') && ' · example'}</span>
                      </Link>
                      <span className="shrink-0 font-mono text-sm text-graphite">{formatDate(s.createdAt)}</span>
                    </li>
                  ))}
                </ul>
              )
            }
          </QueryState>
        </div>
      </section>
    </>
  );
}

function GenerateForm({ jds }: { jds: { id: string; role: string; company: string | null; createdAt: string }[] }) {
  const router = useRouter();
  const queryClient = useQueryClient();
  const [choice, setChoice] = useState('');
  const jdId = choice || jds[0].id;
  const analysis = useCompletedAnalysis(jdId);
  const generate = useMutation({
    mutationFn: questionSets.generate,
    onSuccess: (set) => {
      queryClient.setQueryData(['questions', set.id], set);
      void queryClient.invalidateQueries({ queryKey: ['questions'], exact: true });
      router.push(`/questions/${set.id}`);
    },
  });
  const { reset } = generate;

  useLayoutEffect(() => () => reset(), [reset]);

  return (
    <form
      className="space-y-4"
      onSubmit={(e) => {
        e.preventDefault();
        generate.mutate({ jdId, compatibilityAnalysisId: analysis.id });
      }}
    >
      <Select label="Job description" value={jdId} onChange={(e) => setChoice(e.target.value)} disabled={generate.isPending}>
        {jds.map((j) => (
          <option key={j.id} value={j.id}>{[j.role, j.company, formatDate(j.createdAt)].filter(Boolean).join(' · ')}</option>
        ))}
      </Select>
      {!analysis.checking && (
        <p className="text-sm text-graphite">
          {analysis.id ? (
            'The questions will lean towards the gaps in your latest analysis of this job.'
          ) : (
            <>
              No finished analysis for this job, so the questions follow the description alone.{' '}
              <Link href="/compatibility" className="text-ink underline underline-offset-4">Run one first</Link> to target your gaps.
            </>
          )}
        </p>
      )}
      {generate.isError && <Notice>{generateFailure(generate.error)}</Notice>}
      {generate.isPending ? (
        <Loading label="Writing your questions, which takes a few seconds" />
      ) : (
        <Button type="submit" disabled={analysis.checking}>Generate questions</Button>
      )}
    </form>
  );
}
