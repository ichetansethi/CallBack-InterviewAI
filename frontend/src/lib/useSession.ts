'use client';

import { useSyncExternalStore } from 'react';
import { getToken, sessionEnded, subscribe } from './session';

/** `undefined` until the browser has been asked (server render and first paint). */
export function useToken(): string | null | undefined {
  return useSyncExternalStore<string | null | undefined>(subscribe, getToken, () => undefined);
}

export function useSessionEnded(): boolean {
  return useSyncExternalStore(subscribe, sessionEnded, () => false);
}
