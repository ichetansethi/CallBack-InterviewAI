'use client';

// Original implementation: three slowly breathing dots and the time spent so far.

import { motion, useReducedMotion } from 'motion/react';
import { useEffect, useState } from 'react';

const clock = (seconds: number) => `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;

export function Waiting({ since, detail }: { since: string; detail: string }) {
  const still = useReducedMotion();
  const [now, setNow] = useState(() => Date.now());

  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, []);

  // Never negative, in case this computer's clock is behind the server's.
  const elapsed = Math.max(0, Math.floor((now - Date.parse(since)) / 1000));

  return (
    <div className="border-l-2 border-amber py-1 pl-3">
      <div aria-hidden className="flex gap-2 py-2">
        {[0, 1, 2].map((i) => (
          <motion.span
            key={i}
            data-effect="dot"
            className="size-2 rounded-full bg-amber"
            animate={still ? undefined : { opacity: [0.25, 1, 0.25] }}
            transition={{ duration: 1.8, ease: 'easeInOut', repeat: Infinity, delay: i * 0.3 }}
          />
        ))}
      </div>
      {/* The ticking counter is outside the status so it is not read out every second. */}
      <div role="status">
        <p className="font-semibold">In progress. This takes about two minutes.</p>
        <p className="text-graphite">{detail} You can leave this page and come back.</p>
      </div>
      <p className="mt-1 font-mono text-sm text-graphite">{clock(elapsed)} elapsed</p>
    </div>
  );
}
