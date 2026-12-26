'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { QueryState } from '@/components/ui';
import { auth } from '@/lib/api';

export default function Home() {
  const me = useQuery({ queryKey: ['me'], queryFn: auth.me });
  return (
    <>
      <h1 className="font-serif text-3xl">Your call sheet</h1>
      <div className="mt-4">
        <QueryState query={me}>{(email) => <p>Signed in as {email}.</p>}</QueryState>
      </div>
      <p className="mt-6 border-t border-chalk/40 pt-4 text-chalk">
        Start with{' '}
        <Link href="/documents" className="text-curtain underline underline-offset-4">
          your job description and resume
        </Link>
        . The other steps open as they are built.
      </p>
    </>
  );
}
