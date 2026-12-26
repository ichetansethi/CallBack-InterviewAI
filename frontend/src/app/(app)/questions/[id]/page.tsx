import type { Metadata } from 'next';
import { Suspense } from 'react';
import { QuestionSetView } from '@/components/QuestionSetView';
import { Loading } from '@/components/ui';

export const metadata: Metadata = { title: 'Questions' };

export default function QuestionSetPage() {
  return (
    <Suspense fallback={<Loading />}>
      <QuestionSetView />
    </Suspense>
  );
}
