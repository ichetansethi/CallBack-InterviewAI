'use client';

import Link from 'next/link';
import { usePathname } from 'next/navigation';

const STEPS = [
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
        <li key={step.label} className="border-t border-graphite/40 py-2">
          <span className="mr-3 font-mono text-sm text-graphite">{i + 1}</span>
          <Link href={step.href} aria-current={pathname.startsWith(step.href) ? 'page' : undefined} className="aria-[current=page]:font-semibold aria-[current=page]:underline decoration-amber decoration-2 underline-offset-8">
            {step.label}
          </Link>
        </li>
      ))}
    </ol>
  );
}
