'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useParams } from 'next/navigation';
import { analyses, type Analysis } from '@/lib/api';
import { useAnalysisHistory } from '@/lib/analysisHistory';
import { ExampleDataBanner, startFailure, useDocumentNames, useStartAnalysis } from './analysisShared';
import { Button, Notice, QueryState } from './ui';

const POLL_MS = 4000;
const GIVE_UP_MS = 10 * 60 * 1000;

// What the model is asked to judge for each score (compatibility-service, ScoreOnlyRecorder).
const SCORES = [
  { key: 'skillsOverlap', label: 'Skills overlap', means: 'How far your skills cover the skills the job requires.' },
  { key: 'experienceMatch', label: 'Experience match', means: 'Whether your level and years of experience fit what is asked.' },
  { key: 'keywordCoverage', label: 'Keyword coverage', means: 'How much of the job’s wording and terminology your resume uses.' },
  { key: 'semanticSimilarity', label: 'Overall similarity', means: 'How close the meaning of your experience is to the job description.' },
] as const;

const finished = (a: Analysis) => a.status === 'COMPLETED' || a.status === 'FAILED';

export function AnalysisView() {
  const { id } = useParams<{ id: string }>();
  return <AnalysisDetail key={id} id={id} />;
}

function AnalysisDetail({ id }: { id: string }) {
  const query = useQuery({
    queryKey: ['analysis', id],
    queryFn: () => analyses.get(id),
    refetchInterval: ({ state }) => {
      if (!state.data || finished(state.data)) return false;
      return state.dataUpdatedAt - Date.parse(state.data.createdAt) > GIVE_UP_MS ? false : POLL_MS;
    },
  });
  const history = useAnalysisHistory();
  const names = useDocumentNames();
  const retry = useStartAnalysis();

  return (
    <>
      <p>
        <Link href="/compatibility" className="text-curtain underline underline-offset-4">All analyses</Link>
      </p>
      <h1 className="mt-3 font-serif text-3xl">Compatibility</h1>
      <ExampleDataBanner />
      <div className="mt-6">
        <QueryState query={query}>
          {(analysis) => {
            // What to run again: the analysis says, except for example data, where this browser does.
            const started = history.find((a) => a.id === id) ?? analysis;
            const tooLong = !finished(analysis) && query.dataUpdatedAt - Date.parse(analysis.createdAt) > GIVE_UP_MS;
            const runAgain = (
              <div className="mt-4">
                {retry.isError && <Notice>{startFailure(retry.error)}</Notice>}
                <Button type="button" disabled={retry.isPending} onClick={() => retry.mutate({ jdId: started.jdId, resumeId: started.resumeId })}>
                  {retry.isPending ? 'Starting…' : 'Run it again'}
                </Button>
              </div>
            );
            return (
              <>
                <p className="mb-6 text-chalk">{names(started.jdId, started.resumeId)}</p>

                {!finished(analysis) && !tooLong && (
                  <div role="status" className="border-l-2 border-brass py-1 pl-3">
                    <p className="font-semibold">In progress. This takes about two minutes.</p>
                    <p className="text-chalk">
                      {analysis.status === 'PENDING' ? 'Waiting its turn.' : 'Reading your resume against the job.'} You can leave this page and come back.
                    </p>
                  </div>
                )}

                {tooLong && (
                  <>
                    <Notice onRetry={() => query.refetch()}>This is taking much longer than usual.</Notice>
                    {runAgain}
                  </>
                )}

                {analysis.status === 'FAILED' && (
                  <>
                    <Notice>{analysis.failureReason ?? 'The analysis could not be completed.'}</Notice>
                    {runAgain}
                  </>
                )}

                {analysis.status === 'COMPLETED' && <Result analysis={analysis} />}
              </>
            );
          }}
        </QueryState>
      </div>
    </>
  );
}

function Result({ analysis }: { analysis: Analysis }) {
  const gaps = analysis.suggestions ?? [];
  return (
    <>
      <section aria-label="Scores">
        <dl>
          {SCORES.map(({ key, label, means }) => (
            <div key={key} className="border-t border-chalk/40 py-3">
              <div className="flex items-baseline justify-between gap-4">
                <dt className="font-semibold">{label}</dt>
                <dd className="font-mono text-2xl">
                  {analysis[key] ?? '–'}
                  <span className="text-sm text-chalk"> / 100</span>
                </dd>
              </div>
              <dd className="mt-1 h-1 bg-chalk/20" aria-hidden>
                <span className="block h-1 bg-curtain" style={{ width: `${analysis[key] ?? 0}%` }} />
              </dd>
              <dd className="mt-1 text-sm text-chalk">{means}</dd>
            </div>
          ))}
        </dl>
        <p className="text-sm text-chalk">The scores are the model’s judgment. The changes below show where it found your resume lacking.</p>
      </section>

      <section className="mt-10">
        <h2 className="font-serif text-2xl">What to change</h2>
        {gaps.length === 0 ? (
          <p className="mt-2">No gaps found.</p>
        ) : (
          <ul className="mt-3">
            {gaps.map((gap, i) => (
              <li key={i} className="border-t border-chalk/40 py-3">
                <p className="font-semibold">{gap.jdRequirement}</p>
                <p className="mt-1">{gap.suggestion}</p>
              </li>
            ))}
          </ul>
        )}
      </section>
    </>
  );
}
