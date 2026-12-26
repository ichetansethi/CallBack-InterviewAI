'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useParams } from 'next/navigation';
import { sessions, type Session } from '@/lib/api';
import { formatDate } from '@/lib/format';
import { useSessionName } from './analysisShared';
import { Loading, Notice, QueryState } from './ui';

const POLL_MS = 3000;
// The server stops retrying after about a minute, so past this the feedback is not coming.
const GIVE_UP_MS = 90_000;

const answered = (s: Session) => s.transcript.some((t) => t.speaker === 'CANDIDATE');
const overdue = (s: Session, now: number) => now - Date.parse(s.endedAt) > GIVE_UP_MS;

const SCORES = [
  { key: 'clarityScore', label: 'Clarity' },
  { key: 'structureScore', label: 'Structure' },
  { key: 'technicalDepthScore', label: 'Technical depth' },
] as const;

export function SessionView() {
  const { id } = useParams<{ id: string }>();
  const query = useQuery({
    queryKey: ['session', id],
    queryFn: () => sessions.get(id),
    refetchInterval: ({ state }) => {
      const s = state.data;
      return s && !s.feedback && answered(s) && !overdue(s, state.dataUpdatedAt) ? POLL_MS : false;
    },
  });
  const nameOf = useSessionName();

  return (
    <>
      <p>
        <Link href="/history" className="text-ink underline underline-offset-4">All interviews</Link>
      </p>
      <h1 className="mt-3 font-serif text-3xl">Interview review</h1>
      {id.startsWith('example-') && (
        <p className="mt-4 border border-amber px-3 py-2 text-sm">Example data. This is not one of your interviews.</p>
      )}
      <div className="mt-6">
        <QueryState query={query}>
          {(session) => (
            <>
              <p className="text-graphite">{`${nameOf(session.questionSetId)} · ${formatDate(session.endedAt)}`}</p>

              <section className="mt-6">
                <h2 className="font-serif text-2xl">Feedback</h2>
                <div className="mt-3">
                  {session.feedback ? (
                    <Feedback feedback={session.feedback} />
                  ) : !answered(session) ? (
                    <p>There is no feedback, because there were no answers to assess.</p>
                  ) : overdue(session, query.dataUpdatedAt) ? (
                    <Notice onRetry={() => query.refetch()}>Feedback is unavailable for this interview. The transcript is below.</Notice>
                  ) : (
                    <Loading label="Writing your feedback. This can take a minute" />
                  )}
                </div>
              </section>

              <section className="mt-10">
                <h2 className="font-serif text-2xl">Transcript</h2>
                <ol className="mt-3">
                  {session.transcript.map((t) => (
                    <li key={t.turnIndex} className="border-t border-graphite/40 py-3">
                      <p className="font-mono text-xs uppercase text-graphite">{t.speaker === 'COACH' ? 'Coach' : 'You'}</p>
                      <p className={t.speaker === 'COACH' ? 'mt-1 font-serif text-lg' : 'mt-1'}>{t.text.trim().replace(/\s+/g, ' ')}</p>
                      {t.questionRationale && <p className="mt-1 text-sm text-graphite">Why this was asked: {t.questionRationale}</p>}
                    </li>
                  ))}
                </ol>
              </section>
            </>
          )}
        </QueryState>
      </div>
    </>
  );
}

function Feedback({ feedback }: { feedback: NonNullable<Session['feedback']> }) {
  return (
    <>
      <p>{feedback.overallSummary}</p>
      <dl className="mt-4">
        {SCORES.map(({ key, label }) => (
          <div key={key} className="flex items-baseline justify-between gap-4 border-t border-graphite/40 py-2">
            <dt>{label}</dt>
            <dd className="font-mono text-2xl">
              {feedback[key]}
              <span className="text-sm text-graphite"> / 10</span>
            </dd>
          </div>
        ))}
      </dl>
      {feedback.perQuestion.map((q, i) => (
        <div key={i} className="border-t border-graphite/40 py-3">
          <p className="font-semibold">{q.questionText}</p>
          <p className="mt-1">{q.feedbackText}</p>
        </div>
      ))}
    </>
  );
}
