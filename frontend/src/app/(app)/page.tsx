'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { QueryState } from '@/components/ui';
import { auth } from '@/lib/api';

const NEXT = [
  ['/documents', 'Add your documents', 'The job description and your resume.'],
  ['/compatibility', 'Check the fit', 'Scores and what to change. About two minutes.'],
  ['/questions', 'Get your questions', 'Written for this job, with the reason for each.'],
  ['/interview', 'Rehearse out loud', 'A spoken interview with follow-ups.'],
  ['/history', 'Read the review', 'Transcript and feedback for finished interviews.'],
];

export default function Home() {
  const me = useQuery({ queryKey: ['me'], queryFn: auth.me });
  return (
    <>
      <h1 className="font-serif text-3xl">Your call sheet</h1>
      <div className="mt-4">
        <QueryState query={me}>{(email) => <p>Signed in as {email}.</p>}</QueryState>
      </div>
      <ol className="mt-6">
        {NEXT.map(([href, title, detail]) => (
          <li key={href} className="border-t border-graphite/40 py-3">
            <Link href={href} className="text-ink underline underline-offset-4">{title}</Link>
            <p className="text-graphite">{detail}</p>
          </li>
        ))}
      </ol>
    </>
  );
}
