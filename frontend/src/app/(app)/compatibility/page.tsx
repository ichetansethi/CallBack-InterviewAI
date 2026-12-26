import type { Metadata } from 'next';
import { AnalysisStart } from '@/components/AnalysisStart';

export const metadata: Metadata = { title: 'Compatibility' };

export default function CompatibilityPage() {
  return <AnalysisStart />;
}
