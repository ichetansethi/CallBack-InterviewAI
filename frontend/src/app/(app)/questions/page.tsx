import type { Metadata } from 'next';
import { QuestionStart } from '@/components/QuestionStart';

export const metadata: Metadata = { title: 'Questions' };

export default function QuestionsPage() {
  return <QuestionStart />;
}
