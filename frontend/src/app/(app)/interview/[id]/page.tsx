import { Suspense } from 'react';
import { InterviewRoom } from '@/components/InterviewRoom';
import { Loading } from '@/components/ui';

export default function InterviewRoomPage() {
  return (
    <Suspense fallback={<Loading />}>
      <InterviewRoom />
    </Suspense>
  );
}
