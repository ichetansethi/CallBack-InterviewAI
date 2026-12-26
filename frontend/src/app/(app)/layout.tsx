'use client';

import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { Suspense, useEffect } from 'react';
import { CallSheet } from '@/components/CallSheet';
import { Loading } from '@/components/ui';
import { signOut } from '@/lib/session';
import { useToken } from '@/lib/useSession';

/** Everything in this route group needs a signed-in user. */
export default function SignedInLayout({ children }: { children: React.ReactNode }) {
  const router = useRouter();
  const token = useToken();

  useEffect(() => {
    if (token === null) router.replace('/signin');
  }, [token, router]);

  if (!token) return <main className="p-8"><Loading /></main>;

  // Keyed by token so nothing typed or shown survives into another account.
  return (
    <div key={token} className="mx-auto flex w-full max-w-5xl flex-col gap-8 px-6 py-8 md:flex-row md:gap-12">
      <nav aria-label="Call sheet" className="md:w-48 md:shrink-0">
        <Link href="/" className="font-mono text-sm text-graphite">CALLBACK</Link>
        <Suspense>
          <CallSheet />
        </Suspense>
        <button type="button" onClick={signOut} className="mt-4 text-sm text-graphite underline underline-offset-4">
          Sign out
        </button>
      </nav>
      <main className="w-full max-w-2xl">{children}</main>
    </div>
  );
}
