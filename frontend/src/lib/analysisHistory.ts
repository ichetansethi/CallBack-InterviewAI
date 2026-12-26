'use client';

// The API has no list of analyses, so their ids are remembered in this browser, per account.

import { useMemo, useSyncExternalStore } from 'react';
import { USE_FIXTURES } from './fixtures';
import { getUser } from './session';

export type StartedAnalysis = { id: string; jdId: string; resumeId: string; startedAt: string };

const listeners = new Set<() => void>();
const key = () => `callback.analyses${USE_FIXTURES ? '.example' : ''}.${getUser()}`;
const read = () => localStorage.getItem(key()) ?? '[]';

function parse(stored: string): StartedAnalysis[] {
  try {
    return JSON.parse(stored) as StartedAnalysis[];
  } catch {
    return [];
  }
}

function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

/** Newest first. */
export function rememberAnalysis(analysis: StartedAnalysis) {
  localStorage.setItem(key(), JSON.stringify([analysis, ...parse(read())].slice(0, 20)));
  listeners.forEach((listener) => listener());
}

export function useAnalysisHistory(): StartedAnalysis[] {
  const stored = useSyncExternalStore(subscribe, read, () => '[]');
  return useMemo(() => parse(stored), [stored]);
}
