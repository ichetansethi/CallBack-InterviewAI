'use client';

import { useMutation } from '@tanstack/react-query';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { useEffect, useLayoutEffect, useState } from 'react';
import { ApiError, auth, type Credentials } from '@/lib/api';
import { errorMessage } from '@/lib/errors';
import { startSession } from '@/lib/session';
import { useSessionEnded, useToken } from '@/lib/useSession';
import { Button, Field, Loading, Notice } from './ui';

type Mode = 'signin' | 'register';

class SignInAfterRegisterError extends Error {}

/** bcrypt's limit is 72 bytes, so non-ASCII passwords run out sooner than 72 characters. */
function passwordProblem(password: string): string | null {
  if (password.length < 8) return 'Use at least 8 characters.';
  if (new TextEncoder().encode(password).length > 72) return 'That password is too long. Use a shorter one.';
  return null;
}

async function submit(mode: Mode, credentials: Credentials) {
  if (mode === 'signin') return auth.login(credentials);
  await auth.register(credentials);
  // Registering does not sign in, so do it straight after.
  try {
    return await auth.login(credentials);
  } catch {
    throw new SignInAfterRegisterError();
  }
}

function failureMessage(mode: Mode, error: unknown): string {
  if (error instanceof SignInAfterRegisterError) return 'Your account was created. Sign in to continue.';
  const status = error instanceof ApiError ? error.status : -1;
  if (mode === 'signin' && status === 401) return 'Wrong email or password.';
  if (mode === 'register' && status === 409) return 'That email is already registered. Sign in instead.';
  if (status === 400) return 'Check the email address and password, then try again.';
  return errorMessage(error);
}

export function AuthForm({ mode }: { mode: Mode }) {
  const router = useRouter();
  const token = useToken();
  const ended = useSessionEnded();
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [invalid, setInvalid] = useState<string | null>(null);
  const attempt = useMutation({ mutationFn: (c: Credentials) => submit(mode, c), onSuccess: startSession });
  const { reset } = attempt;

  useEffect(() => {
    if (token) router.replace('/');
  }, [token, router]);

  // Next keeps pages alive after navigating away: don't keep the password or an old error.
  useLayoutEffect(
    () => () => {
      setPassword('');
      setInvalid(null);
      reset();
    },
    [reset],
  );

  if (token !== null) return <main className="p-8"><Loading /></main>;

  const onSubmit = (event: React.FormEvent) => {
    event.preventDefault();
    const problem = mode === 'register' ? passwordProblem(password) : null;
    setInvalid(problem);
    if (!problem) attempt.mutate({ email: email.trim(), password });
  };

  const registering = mode === 'register';
  return (
    <main className="mx-auto w-full max-w-sm px-6 py-16">
      <p className="font-mono text-sm text-graphite">CALLBACK</p>
      <h1 className="mt-2 font-serif text-3xl">{registering ? 'Create your account' : 'Sign in'}</h1>
      <p className="mt-2 text-graphite">Rehearse the interview before it counts.</p>

      <form onSubmit={onSubmit} className="mt-8 space-y-6">
        {ended && !attempt.isError && <Notice>Your session ended. Sign in again.</Notice>}
        <Field label="Email" type="email" name="email" autoComplete="email" required value={email} onChange={(e) => setEmail(e.target.value)} />
        <Field
          label="Password"
          type="password"
          name="password"
          autoComplete={registering ? 'new-password' : 'current-password'}
          required
          hint={registering ? '8 characters or more.' : undefined}
          value={password}
          onChange={(e) => setPassword(e.target.value)}
        />
        {invalid && <Notice>{invalid}</Notice>}
        {attempt.isError && <Notice>{failureMessage(mode, attempt.error)}</Notice>}
        <Button type="submit" disabled={attempt.isPending}>
          {attempt.isPending ? 'One moment…' : registering ? 'Create account' : 'Sign in'}
        </Button>
      </form>

      <p className="mt-8 border-t border-graphite/40 pt-4">
        {registering ? 'Already have an account? ' : 'New here? '}
        <Link href={registering ? '/signin' : '/register'} className="text-ink underline underline-offset-4">
          {registering ? 'Sign in' : 'Create an account'}
        </Link>
      </p>
    </main>
  );
}
