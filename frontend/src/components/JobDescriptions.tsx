'use client';

import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useLayoutEffect, useState } from 'react';
import { jobDescriptions } from '@/lib/api';
import { errorMessage } from '@/lib/errors';
import { formatDate, newestFirst } from '@/lib/format';
import { Button, Field, Notice, QueryState, TextArea } from './ui';

const EMPTY = { role: '', company: '', rawText: '' };

export function JobDescriptions() {
  const queryClient = useQueryClient();
  const list = useQuery({ queryKey: ['jd'], queryFn: jobDescriptions.list });
  const [draft, setDraft] = useState(EMPTY);
  const [invalid, setInvalid] = useState<string | null>(null);
  const add = useMutation({
    mutationFn: jobDescriptions.create,
    onSuccess: () => {
      setDraft(EMPTY);
      return queryClient.invalidateQueries({ queryKey: ['jd'] });
    },
  });
  const { reset } = add;

  // The page stays alive after navigating away: keep the draft, drop old messages.
  useLayoutEffect(
    () => () => {
      setInvalid(null);
      reset();
    },
    [reset],
  );

  const set = (key: keyof typeof EMPTY) => (e: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) =>
    setDraft((d) => ({ ...d, [key]: e.target.value }));

  const onSubmit = (event: React.FormEvent) => {
    event.preventDefault();
    const role = draft.role.trim();
    const problem = !role ? 'Enter the role.' : !draft.rawText.trim() ? 'Paste the job description.' : null;
    setInvalid(problem);
    if (!problem) add.mutate({ role, company: draft.company.trim() || null, rawText: draft.rawText });
  };

  return (
    <section aria-labelledby="jd-heading">
      <h2 id="jd-heading" className="font-serif text-2xl">Job descriptions</h2>
      <form onSubmit={onSubmit} noValidate className="mt-4 space-y-5">
        <Field label="Role" name="role" value={draft.role} onChange={set('role')} />
        <Field label="Company (optional)" name="company" value={draft.company} onChange={set('company')} />
        <TextArea label="Job description" name="rawText" rows={8} value={draft.rawText} onChange={set('rawText')} />
        {invalid && <Notice>{invalid}</Notice>}
        {add.isError && <Notice>{errorMessage(add.error)}</Notice>}
        {add.isSuccess && <p role="status">Saved {add.data.role}.</p>}
        <Button type="submit" disabled={add.isPending}>{add.isPending ? 'Saving…' : 'Save job description'}</Button>
      </form>

      <div className="mt-6">
        <QueryState query={list}>
          {(items) =>
            items.length === 0 ? (
              <p className="text-graphite">None saved yet.</p>
            ) : (
              <ul>
                {newestFirst(items, (jd) => jd.createdAt).map((jd) => (
                  <li key={jd.id} className="flex justify-between gap-4 border-t border-graphite/40 py-3">
                    <span className="min-w-0 break-words">
                      {jd.role}
                      {jd.company && <span className="text-graphite"> · {jd.company}</span>}
                    </span>
                    <span className="shrink-0 font-mono text-sm text-graphite">{formatDate(jd.createdAt)}</span>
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
