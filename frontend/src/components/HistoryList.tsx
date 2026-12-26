'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { sessions } from '@/lib/api';
import { formatDate, newestFirst } from '@/lib/format';
import { lastEnded } from '@/lib/interview';
import { useSessionName } from './analysisShared';
import { QueryState } from './ui';

export function HistoryList() {
  const history = useQuery({
    queryKey: ['sessions'],
    queryFn: sessions.list,
    // Right after an interview ends, the new entry can be a couple of seconds behind.
    refetchInterval: ({ state }) => (state.dataUpdatedAt - lastEnded() < 15_000 ? 3000 : false),
  });
  const nameOf = useSessionName();

  return (
    <>
      <h1 className="font-serif text-3xl">History</h1>
      <p className="mt-2 text-graphite">Interviews the coach brought to an end. One you left part-way is not listed.</p>
      <div className="mt-8">
        <QueryState query={history}>
          {(items) =>
            items.length === 0 ? (
              <p>
                No finished interviews yet.{' '}
                <Link href="/interview" className="text-ink underline underline-offset-4">Start one</Link>.
              </p>
            ) : (
              <ul>
                {newestFirst(items, (s) => s.endedAt).map((s) => (
                  <li key={s.id} className="flex justify-between gap-4 border-t border-graphite/40 py-3">
                    <Link href={`/history/${s.id}`} className="min-w-0 break-words text-ink underline underline-offset-4">
                      {nameOf(s.questionSetId)}
                    </Link>
                    <span className="shrink-0 font-mono text-sm text-graphite">{formatDate(s.endedAt)}</span>
                  </li>
                ))}
              </ul>
            )
          }
        </QueryState>
      </div>
    </>
  );
}
