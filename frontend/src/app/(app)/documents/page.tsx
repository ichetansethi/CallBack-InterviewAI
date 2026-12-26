import type { Metadata } from 'next';
import { JobDescriptions } from '@/components/JobDescriptions';
import { Resumes } from '@/components/Resumes';

export const metadata: Metadata = { title: 'Documents' };

export default function DocumentsPage() {
  return (
    <>
      <h1 className="font-serif text-3xl">Documents</h1>
      <p className="mt-2 text-graphite">The job you are going for, and the resume you are going with.</p>
      <div className="mt-8 space-y-12">
        <JobDescriptions />
        <Resumes />
      </div>
    </>
  );
}
