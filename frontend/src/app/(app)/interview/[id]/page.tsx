import type { Metadata } from 'next';
import { Suspense } from 'react';
import { InterviewRoom } from '@/components/InterviewRoom';
import { Loading } from '@/components/ui';

export const metadata: Metadata = { title: 'Interview room' };

export default function InterviewRoomPage() {
  return (
    <Suspense fallback={<Loading />}>
      <InterviewRoom />
    </Suspense>
  );
}
