'use client';

// A finished analysis on one screen: verdict, four scores, then what to do about it.
// The verdict and overall score come from the server; nothing is judged here.

import { CircleCheckIcon, CircleXIcon, PencilLineIcon } from 'lucide-react';
import { motion, useReducedMotion } from 'motion/react';
import type { Analysis } from '@/lib/api';

// Class names are written out in full so Tailwind can find them.
const VERDICTS = {
  STRONG: {
    label: 'Strong match',
    Icon: CircleCheckIcon,
    banner: 'border-match-strong bg-match-strong-tint text-match-strong-text',
    bar: 'bg-match-strong',
  },
  AVERAGE: {
    label: 'Needs a resume rewrite',
    Icon: PencilLineIcon,
    banner: 'border-match-average bg-match-average-tint text-match-average-text',
    bar: 'bg-match-average',
  },
  LOW: {
    label: 'Low match: skip this role',
    Icon: CircleXIcon,
    banner: 'border-match-low bg-match-low-tint text-match-low-text',
    bar: 'bg-match-low',
  },
};

const SCORES = [
  { key: 'skillsOverlap', label: 'Skills overlap', means: 'Required skills your resume covers.' },
  { key: 'experienceMatch', label: 'Experience match', means: 'Your level and years against what is asked.' },
  { key: 'keywordCoverage', label: 'Keyword coverage', means: 'The job’s terms that your resume uses.' },
  { key: 'semanticSimilarity', label: 'Overall similarity', means: 'How close your experience reads to the job.' },
] as const;

/** How many missing requirements to give as the reason for a low match. */
const TOP_GAPS = 3;

type Gap = NonNullable<Analysis['suggestions']>[number];

export function AnalysisResult({ analysis }: { analysis: Analysis }) {
  const still = useReducedMotion();
  const verdict = analysis.verdict ? VERDICTS[analysis.verdict] : null;

  return (
    <>
      {verdict && (
        <section aria-label="Verdict" className={`flex flex-wrap items-center justify-between gap-4 border-l-4 px-4 py-3 ${verdict.banner}`}>
          <p className="flex items-center gap-3 font-serif text-2xl">
            <verdict.Icon aria-hidden className="size-7 shrink-0" />
            {verdict.label}
          </p>
          <p>
            <span className="sr-only">Overall score </span>
            <span className="font-mono text-5xl">{analysis.overallScore}</span>
            <span className="font-mono text-sm"> / 100</span>
          </p>
        </section>
      )}

      <dl className="mt-5 grid gap-x-8 gap-y-4 sm:grid-cols-2">
        {SCORES.map(({ key, label, means }) => (
          <div key={key}>
            <div className="flex items-baseline justify-between gap-3">
              <dt className="font-semibold">{label}</dt>
              <dd className="font-mono text-xl">{analysis[key] ?? '–'}</dd>
            </div>
            <dd aria-hidden className="mt-1 h-2 bg-graphite/20">
              <motion.span
                data-effect="bar"
                className={`block h-2 origin-left ${verdict?.bar ?? 'bg-ink'}`}
                style={{ width: `${analysis[key] ?? 0}%` }}
                initial={still ? false : { scaleX: 0 }}
                animate={{ scaleX: 1 }}
                transition={{ duration: 0.7, ease: 'easeOut' }}
              />
            </dd>
            <dd className="mt-1 text-sm text-graphite">{means}</dd>
          </div>
        ))}
      </dl>

      <section className="mt-8">
        <NextSteps verdict={analysis.verdict} gaps={analysis.suggestions ?? []} />
      </section>
    </>
  );
}

function NextSteps({ verdict, gaps }: { verdict: Analysis['verdict']; gaps: Gap[] }) {
  if (verdict === 'LOW') {
    return (
      <>
        <h2 className="font-serif text-2xl">Why: what is missing</h2>
        {gaps.length === 0 ? (
          <p className="mt-2">No specific missing requirements were listed.</p>
        ) : (
          <ul className="mt-3">
            {gaps.slice(0, TOP_GAPS).map((gap, i) => (
              <li key={i} className="border-t border-graphite/40 py-2 font-semibold">{gap.jdRequirement}</li>
            ))}
          </ul>
        )}
        {gaps.length > TOP_GAPS && <p className="text-sm text-graphite">And {gaps.length - TOP_GAPS} more.</p>}
      </>
    );
  }

  const checklist = verdict === 'AVERAGE';
  const title = checklist ? 'Rewrite checklist' : verdict === 'STRONG' ? 'Minor tweaks' : 'What to change';

  return (
    <>
      <h2 className="font-serif text-2xl">{title}</h2>
      {gaps.length === 0 ? (
        <p className="mt-2">{verdict === 'STRONG' ? 'No tweaks needed.' : 'No specific changes were suggested.'}</p>
      ) : (
        <>
          {checklist && <p className="text-sm text-graphite">Ticks are not saved.</p>}
          <ul className="mt-3">
            {gaps.map((gap, i) => {
              const text = (
                <span>
                  <span className="block font-semibold">{gap.jdRequirement}</span>
                  {gap.suggestion}
                </span>
              );
              return (
                <li key={i} className="border-t border-graphite/40 py-3">
                  {checklist ? (
                    <label className="flex gap-3">
                      <input type="checkbox" className="mt-1 size-4 shrink-0 accent-ink" />
                      {text}
                    </label>
                  ) : (
                    text
                  )}
                </li>
              );
            })}
          </ul>
        </>
      )}
    </>
  );
}
