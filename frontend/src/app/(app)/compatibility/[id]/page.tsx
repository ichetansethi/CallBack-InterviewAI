import type { Metadata } from 'next';
import { Suspense } from 'react';
import { AnalysisView } from '@/components/AnalysisView';
import { Loading } from '@/components/ui';

export const metadata: Metadata = { title: 'Compatibility' };

export default function AnalysisPage() {
  return (
    <Suspense fallback={<Loading />}>
      <AnalysisView />
    </Suspense>
  );
}
