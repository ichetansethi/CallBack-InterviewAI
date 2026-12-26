import type { Metadata } from 'next';
import { Suspense } from 'react';
import { SessionView } from '@/components/SessionView';
import { Loading } from '@/components/ui';

export const metadata: Metadata = { title: 'Interview review' };

export default function SessionPage() {
  return (
    <Suspense fallback={<Loading />}>
      <SessionView />
    </Suspense>
  );
}
