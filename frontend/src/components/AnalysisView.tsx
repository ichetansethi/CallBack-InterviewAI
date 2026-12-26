'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useParams } from 'next/navigation';
import { analyses, type Analysis } from '@/lib/api';
import { useAnalysisHistory } from '@/lib/analysisHistory';
import { AnalysisResult } from './AnalysisResult';
import { ExampleDataBanner, startFailure, useDocumentNames, useStartAnalysis } from './analysisShared';
import { Waiting } from './effects/Waiting';
import { Button, Notice, QueryState } from './ui';

const POLL_MS = 4000;
const GIVE_UP_MS = 10 * 60 * 1000;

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
        <Link href="/compatibility" className="text-ink underline underline-offset-4">All analyses</Link>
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
                <p className="mb-6 text-graphite">{names(started.jdId, started.resumeId)}</p>

                {!finished(analysis) && !tooLong && (
                  <Waiting
                    since={analysis.createdAt}
                    detail={analysis.status === 'PENDING' ? 'Waiting its turn.' : 'Reading your resume against the job.'}
                  />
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

                {analysis.status === 'COMPLETED' && <AnalysisResult analysis={analysis} />}
              </>
            );
          }}
        </QueryState>
      </div>
    </>
  );
}
