'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { questionSets } from '@/lib/api';
import { formatDate, newestFirst } from '@/lib/format';
import { useJdName } from './analysisShared';
import { QueryState } from './ui';

export function InterviewList() {
  const sets = useQuery({ queryKey: ['questions'], queryFn: questionSets.list });
  const jdName = useJdName();

  return (
    <>
      <h1 className="font-serif text-3xl">Interview</h1>
      <p className="mt-2 text-graphite">Pick the set to rehearse. If you left one part-way, it carries on from there.</p>
      <div className="mt-8">
        <QueryState query={sets}>
          {(items) => {
            // The server only interviews sets it generated itself, not example ones.
            const real = newestFirst(items.filter((s) => !s.id.startsWith('example-')), (s) => s.createdAt);
            if (real.length === 0) {
              return (
                <p>
                  There is no question set to interview on yet.{' '}
                  <Link href="/questions" className="text-ink underline underline-offset-4">Go to Questions</Link>. Example sets cannot be used here.
                </p>
              );
            }
            return (
              <ul>
                {real.map((s) => (
                  <li key={s.id} className="flex justify-between gap-4 border-t border-graphite/40 py-3">
                    <Link href={`/interview/${s.id}`} className="min-w-0 break-words text-ink underline underline-offset-4">
                      {jdName(s.jdId) || 'Question set'}
                      <span className="text-graphite"> · {s.questions.length} questions</span>
                    </Link>
                    <span className="shrink-0 font-mono text-sm text-graphite">{formatDate(s.createdAt)}</span>
                  </li>
                ))}
              </ul>
            );
          }}
        </QueryState>
      </div>
    </>
  );
}
