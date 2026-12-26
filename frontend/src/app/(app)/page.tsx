'use client';

import { useQuery } from '@tanstack/react-query';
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
        The steps on the left open as they are built, starting with your job description and resume.
      </p>
    </>
  );
}
