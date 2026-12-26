'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useLayoutEffect, useState } from 'react';
import { jobDescriptions, resumes } from '@/lib/api';
import { useAnalysisHistory } from '@/lib/analysisHistory';
import { formatDate, newestFirst } from '@/lib/format';
import { ExampleDataBanner, startFailure, useDocumentNames, useStartAnalysis } from './analysisShared';
import { Button, Notice, QueryState, Select } from './ui';

export function AnalysisStart() {
  const jds = useQuery({ queryKey: ['jd'], queryFn: jobDescriptions.list });
  const files = useQuery({ queryKey: ['resumes'], queryFn: resumes.list });
  const history = useAnalysisHistory();
  const names = useDocumentNames();
  const [jdChoice, setJdChoice] = useState('');
  const [resumeChoice, setResumeChoice] = useState('');
  const start = useStartAnalysis();
  const { reset } = start;

  useLayoutEffect(() => () => reset(), [reset]);

  return (
    <>
      <h1 className="font-serif text-3xl">Compatibility</h1>
      <p className="mt-2 text-graphite">How well your resume answers the job, and what to change.</p>
      <ExampleDataBanner />

      <div className="mt-8">
        <QueryState query={jds}>
          {(jdList) => (
            <QueryState query={files}>
              {(fileList) => {
                if (jdList.length === 0 || fileList.length === 0) {
                  return (
                    <p>
                      You need a job description and a resume first.{' '}
                      <Link href="/documents" className="text-ink underline underline-offset-4">Add them in Documents</Link>.
                    </p>
                  );
                }
                const sortedJds = newestFirst(jdList, (j) => j.createdAt);
                const sortedFiles = newestFirst(fileList, (r) => r.uploadedAt);
                // Default to the newest of each.
                const jdId = jdChoice || sortedJds[0].id;
                const resumeId = resumeChoice || sortedFiles[0].id;
                return (
                  <form
                    className="space-y-5"
                    onSubmit={(e) => {
                      e.preventDefault();
                      start.mutate({ jdId, resumeId });
                    }}
                  >
                    <Select label="Job description" value={jdId} onChange={(e) => setJdChoice(e.target.value)}>
                      {sortedJds.map((j) => (
                        <option key={j.id} value={j.id}>{[j.role, j.company, formatDate(j.createdAt)].filter(Boolean).join(' · ')}</option>
                      ))}
                    </Select>
                    <Select label="Resume" value={resumeId} onChange={(e) => setResumeChoice(e.target.value)}>
                      {sortedFiles.map((r) => (
                        <option key={r.id} value={r.id}>{`${r.originalFilename} · ${formatDate(r.uploadedAt)}`}</option>
                      ))}
                    </Select>
                    {start.isError && <Notice>{startFailure(start.error)}</Notice>}
                    <Button type="submit" disabled={start.isPending}>{start.isPending ? 'Starting…' : 'Analyse'}</Button>
                  </form>
                );
              }}
            </QueryState>
          )}
        </QueryState>
      </div>

      {history.length > 0 && (
        <section className="mt-10">
          <h2 className="font-serif text-2xl">Earlier analyses</h2>
          <p className="text-sm text-graphite">Remembered in this browser only.</p>
          <ul className="mt-3">
            {history.map((a) => (
              <li key={a.id} className="flex justify-between gap-4 border-t border-graphite/40 py-3">
                <Link href={`/compatibility/${a.id}`} className="min-w-0 break-words text-ink underline underline-offset-4">
                  {names(a.jdId, a.resumeId) || 'Analysis'}
                </Link>
                <span className="shrink-0 font-mono text-sm text-graphite">{formatDate(a.startedAt)}</span>
              </li>
            ))}
          </ul>
        </section>
      )}
    </>
  );
}
