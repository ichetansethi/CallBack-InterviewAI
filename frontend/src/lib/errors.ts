import { ApiError } from './api';

/** Error bodies carry no detail (and 429's is empty), so the text comes from the status. */
export function errorMessage(error: unknown): string {
  const status = error instanceof ApiError ? error.status : -1;
  if (status === 0) return 'We could not reach the server. Check that it is running, then try again.';
  if (status === 401) return 'Your session ended. Sign in again.';
  if (status === 404) return 'We could not find that.';
  if (status === 429) return 'That was a lot of requests at once. Wait a moment, then try again.';
  if (status >= 500) return 'The server had a problem. Try again in a moment.';
  return 'Something went wrong. Try again.';
}
