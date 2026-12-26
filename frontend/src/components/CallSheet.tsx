'use client';

import Link from 'next/link';
import { usePathname } from 'next/navigation';

// Steps without an href are not built yet.
export const STEPS: { label: string; href?: string }[] = [
  { label: 'Documents', href: '/documents' },
  { label: 'Compatibility', href: '/compatibility' },
  { label: 'Questions', href: '/questions' },
  { label: 'Interview', href: '/interview' },
  { label: 'History', href: '/history' },
];

export function CallSheet() {
  const pathname = usePathname();
  return (
    <ol className="mt-6 flex flex-wrap gap-x-5 md:block">
      {STEPS.map((step, i) => (
        <li key={step.label} className="border-t border-chalk/40 py-2">
          <span className="mr-3 font-mono text-sm text-brass">{i + 1}</span>
          {step.href ? (
            <Link href={step.href} aria-current={pathname.startsWith(step.href) ? 'page' : undefined} className="aria-[current=page]:text-curtain aria-[current=page]:font-semibold">
              {step.label}
            </Link>
          ) : (
            <span className="text-chalk">{step.label}</span>
          )}
        </li>
      ))}
    </ol>
  );
}
