import { Suspense } from 'react';
import { AnalysisView } from '@/components/AnalysisView';
import { Loading } from '@/components/ui';

export default function AnalysisPage() {
  return (
    <Suspense fallback={<Loading />}>
      <AnalysisView />
    </Suspense>
  );
}
