import type { Metadata } from 'next';
import { InterviewList } from '@/components/InterviewList';

export const metadata: Metadata = { title: 'Interview' };

export default function InterviewPage() {
  return <InterviewList />;
}
