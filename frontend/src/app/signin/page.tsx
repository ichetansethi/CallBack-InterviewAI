import type { Metadata } from 'next';
import { AuthForm } from '@/components/AuthForm';
import { Spotlight } from '@/components/effects/Spotlight';

export const metadata: Metadata = { title: 'Sign in' };

export default function SignInPage() {
  return (
    <>
      <Spotlight />
      <AuthForm mode="signin" />
    </>
  );
}
