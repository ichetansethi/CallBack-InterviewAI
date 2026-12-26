// The shared loading, error and form pieces. Every screen uses these.

import { errorMessage } from '@/lib/errors';

export function Loading({ label = 'Loading' }: { label?: string }) {
  return (
    <p role="status" className="text-chalk">
      {label}…
    </p>
  );
}

export function Notice({ children, onRetry }: { children: React.ReactNode; onRetry?: () => void }) {
  return (
    <div role="alert" className="border-l-2 border-curtain py-1 pl-3">
      <p>{children}</p>
      {onRetry && (
        <button type="button" onClick={onRetry} className="mt-1 text-curtain underline underline-offset-4">
          Try again
        </button>
      )}
    </div>
  );
}

type QueryLike<T> = { data: T | undefined; error: unknown; isPending: boolean; refetch: () => unknown };

/** Renders a query's loading and error states, and its data once there is some. */
export function QueryState<T>({ query, children }: { query: QueryLike<T>; children: (data: T) => React.ReactNode }) {
  if (query.data !== undefined) return children(query.data);
  if (query.isPending) return <Loading />;
  return <Notice onRetry={() => query.refetch()}>{errorMessage(query.error)}</Notice>;
}

export function Field({ label, hint, ...input }: { label: string; hint?: string } & React.InputHTMLAttributes<HTMLInputElement>) {
  return (
    <label className="block">
      <span className="text-sm">{label}</span>
      <input {...input} className="mt-1 block w-full border-b border-chalk bg-transparent py-2 outline-none focus:border-curtain focus:border-b-2" />
      {hint && <span className="mt-1 block text-sm text-chalk">{hint}</span>}
    </label>
  );
}

export function Button(props: React.ButtonHTMLAttributes<HTMLButtonElement>) {
  return <button {...props} className="bg-curtain px-5 py-2.5 text-paper disabled:opacity-60" />;
}

export function TextArea({ label, ...input }: { label: string } & React.TextareaHTMLAttributes<HTMLTextAreaElement>) {
  return (
    <label className="block">
      <span className="text-sm">{label}</span>
      <textarea {...input} className="mt-1 block w-full border border-chalk bg-transparent p-2 outline-none focus:border-curtain focus:ring-1 focus:ring-curtain" />
    </label>
  );
}

export function Select({ label, children, ...select }: { label: string } & React.SelectHTMLAttributes<HTMLSelectElement>) {
  return (
    <label className="block">
      <span className="text-sm">{label}</span>
      <select {...select} className="mt-1 block w-full border-b border-chalk bg-transparent py-2 outline-none focus:border-b-2 focus:border-curtain">
        {children}
      </select>
    </label>
  );
}
