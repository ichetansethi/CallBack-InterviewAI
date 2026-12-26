import Link from 'next/link';

export default function NotFound() {
  return (
    <main className="mx-auto max-w-2xl px-6 py-16">
      <h1 className="font-serif text-3xl">There is no page here</h1>
      <p className="mt-4">
        <Link href="/" className="text-curtain underline underline-offset-4">Back to your call sheet</Link>
      </p>
    </main>
  );
}
