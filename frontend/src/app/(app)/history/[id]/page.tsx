import { Suspense } from 'react';
import { SessionView } from '@/components/SessionView';
import { Loading } from '@/components/ui';

export default function SessionPage() {
  return (
    <Suspense fallback={<Loading />}>
      <SessionView />
    </Suspense>
  );
}
