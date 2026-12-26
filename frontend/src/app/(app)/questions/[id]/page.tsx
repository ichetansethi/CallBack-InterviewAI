import { Suspense } from 'react';
import { QuestionSetView } from '@/components/QuestionSetView';
import { Loading } from '@/components/ui';

export default function QuestionSetPage() {
  return (
    <Suspense fallback={<Loading />}>
      <QuestionSetView />
    </Suspense>
  );
}
