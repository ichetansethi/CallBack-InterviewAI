'use client';

// Original implementation: a soft brass light that drifts slowly behind the sign-in form.

import { motion, useReducedMotion } from 'motion/react';

export function Spotlight() {
  const still = useReducedMotion();
  return (
    <motion.div
      aria-hidden
      data-effect="spotlight"
      className="pointer-events-none fixed inset-x-0 top-0 -z-10 h-[32rem]"
      style={{
        background: 'radial-gradient(ellipse 45% 60% at 50% 25%, color-mix(in srgb, var(--color-brass) 24%, transparent), transparent 70%)',
      }}
      animate={still ? undefined : { x: [0, 40, 0, -40, 0] }}
      transition={{ duration: 18, ease: 'easeInOut', repeat: Infinity }}
    />
  );
}
