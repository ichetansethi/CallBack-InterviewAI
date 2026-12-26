'use client';

// Original implementation: the coach's words fade in one after another.

import { motion, useReducedMotion } from 'motion/react';

const FADE = 0.25;
/** The last word has finished by this many seconds, however long the caption is. */
const LIMIT = 1.4;

export function Caption({ text, className }: { text: string | null; className: string }) {
  const still = useReducedMotion();
  const words = text?.split(/\s+/).filter(Boolean) ?? [];
  const step = Math.min(0.06, (LIMIT - FADE) / Math.max(1, words.length - 1));

  return (
    <>
      {/* Screen readers get the whole caption at once. The region stays mounted so changes are announced. */}
      <p aria-live="polite" className="sr-only">{text}</p>
      {text && (
        <p key={text} aria-hidden className={className}>
          {still
            ? text
            : words.map((word, i) => (
                <motion.span key={i} initial={{ opacity: 0 }} animate={{ opacity: 1 }} transition={{ duration: FADE, delay: i * step }}>
                  {word}{' '}
                </motion.span>
              ))}
        </p>
      )}
    </>
  );
}
