'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useParams } from 'next/navigation';
import { questionSets } from '@/lib/api';
import { formatDate } from '@/lib/format';
import { useJdName } from './analysisShared';
import { QueryState } from './ui';

export function QuestionSetView() {
  const { id } = useParams<{ id: string }>();
  const set = useQuery({ queryKey: ['questions', id], queryFn: () => questionSets.get(id) });
  const jdName = useJdName();

  return (
    <>
      <p>
        <Link href="/questions" className="text-ink underline underline-offset-4">All question sets</Link>
      </p>
      <h1 className="mt-3 font-serif text-3xl">Questions</h1>
      {id.startsWith('example-') && (
        <p className="mt-4 border border-amber px-3 py-2 text-sm">Example data. These questions were not written for your job description.</p>
      )}
      <div className="mt-6">
        <QueryState query={set}>
          {(data) => (
            <>
              <p className="text-graphite">{[jdName(data.jdId), formatDate(data.createdAt)].filter(Boolean).join(' · ')}</p>
              {!data.id.startsWith('example-') && (
                <p className="mt-3">
                  <Link href={`/interview/${data.id}`} className="text-ink underline underline-offset-4">Rehearse these</Link>
                </p>
              )}
              {/* Returned in interview order. */}
              <ol className="mt-4">
                {data.questions.map((q, i) => (
                  <li key={i} className="flex gap-4 border-t border-graphite/40 py-4">
                    <span className="font-mono text-graphite">{i + 1}</span>
                    <div className="min-w-0">
                      <p className="font-mono text-xs uppercase text-graphite">{q.category}</p>
                      <p className="mt-1 font-serif text-lg">{q.questionText}</p>
                      <p className="mt-2 text-sm text-graphite">Why: {q.rationale}</p>
                    </div>
                  </li>
                ))}
              </ol>
            </>
          )}
        </QueryState>
      </div>
    </>
  );
}
