'use client';

import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useLayoutEffect, useState } from 'react';
import { resumes } from '@/lib/api';
import { errorMessage } from '@/lib/errors';
import { formatDate, formatSize, newestFirst } from '@/lib/format';
import { checkResume } from '@/lib/resumeFile';
import { Button, Notice, QueryState } from './ui';

/** A damaged file is still accepted, with no text. Check so the person can be told now. */
async function upload(file: File) {
  const resume = await resumes.upload(file);
  // The upload has succeeded: failing to read the text back must not look like a failed upload.
  const text = await resumes.text(resume.id).catch(() => null);
  return { resume, unreadable: text !== null && text.trim() === '' };
}

export function Resumes() {
  const queryClient = useQueryClient();
  const list = useQuery({ queryKey: ['resumes'], queryFn: resumes.list });
  const [invalid, setInvalid] = useState<string | null>(null);
  const add = useMutation({
    mutationFn: upload,
    onSuccess: () => queryClient.invalidateQueries({ queryKey: ['resumes'] }),
  });
  const { reset } = add;

  useLayoutEffect(
    () => () => {
      setInvalid(null);
      reset();
    },
    [reset],
  );

  const onSubmit = (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const form = event.currentTarget;
    const chosen = (form.elements.namedItem('file') as HTMLInputElement).files?.[0];
    const checked = chosen ? checkResume(chosen) : { problem: 'Choose a file first.' };
    reset();
    setInvalid('problem' in checked ? checked.problem : null);
    if ('file' in checked) add.mutate(checked.file, { onSuccess: () => form.reset() });
  };

  return (
    <section aria-labelledby="resume-heading">
      <h2 id="resume-heading" className="font-serif text-2xl">Resumes</h2>
      <form onSubmit={onSubmit} className="mt-4 space-y-4">
        <label className="block">
          <span className="text-sm">Resume file</span>
          <input
            type="file"
            name="file"
            accept=".pdf,.docx"
            className="mt-1 block w-full file:mr-4 file:border file:border-ink file:bg-transparent file:px-3 file:py-1.5 file:text-ink"
          />
          <span className="mt-1 block text-sm text-graphite">PDF or DOCX, up to 5 MB.</span>
        </label>
        {invalid && <Notice>{invalid}</Notice>}
        {add.isError && <Notice>{errorMessage(add.error)}</Notice>}
        {add.data &&
          (add.data.unreadable ? (
            <Notice>
              {add.data.resume.originalFilename} was uploaded, but no text could be read from it. It may be damaged or a scan. Upload another copy.
            </Notice>
          ) : (
            <p role="status">Uploaded {add.data.resume.originalFilename}.</p>
          ))}
        <Button type="submit" disabled={add.isPending}>{add.isPending ? 'Uploading…' : 'Upload resume'}</Button>
      </form>

      <div className="mt-6">
        <QueryState query={list}>
          {(items) =>
            items.length === 0 ? (
              <p className="text-graphite">None uploaded yet.</p>
            ) : (
              <ul>
                {newestFirst(items, (r) => r.uploadedAt).map((r) => (
                  <li key={r.id} className="flex justify-between gap-4 border-t border-graphite/40 py-3">
                    <span className="min-w-0 break-words">
                      {r.originalFilename}
                      <span className="font-mono text-sm text-graphite"> · {formatSize(r.fileSizeBytes)}</span>
                    </span>
                    <span className="shrink-0 font-mono text-sm text-graphite">{formatDate(r.uploadedAt)}</span>
                  </li>
                ))}
              </ul>
            )
          }
        </QueryState>
      </div>
    </section>
  );
}
