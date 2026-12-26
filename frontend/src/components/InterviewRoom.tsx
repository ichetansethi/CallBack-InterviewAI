'use client';

import Link from 'next/link';
import { useRouter, useParams } from 'next/navigation';
import { useCallback, useRef } from 'react';
import { useInterview } from '@/lib/useInterview';
import { Caption } from './effects/Caption';

/** After this many failed turns in a row, stop asking the person to repeat themselves. */
const MANY_ERRORS = 3;

export function InterviewRoom() {
  const { id } = useParams<{ id: string }>();
  return <Room key={id} id={id} />;
}

function Room({ id }: { id: string }) {
  const router = useRouter();
  const spotlight = useRef<HTMLDivElement>(null);
  // Written straight to the element: ten re-renders a second for a level would be waste.
  const onLevel = useCallback((level: number) => {
    spotlight.current?.style.setProperty('--level', String(Math.min(1, level * 6)));
  }, []);
  const { state, start, reconnect, leave } = useInterview(id, onLevel);
  const { phase, thinking, playing, pending, errors, problem } = state;

  const progress = pending?.progress ?? state.progress;
  const reply = pending?.reply ?? state.reply;
  const heard = pending?.heard ?? state.heard;
  const yourTurn = phase === 'live' && !thinking && !playing;

  const status =
    phase === 'connecting' ? 'Connecting'
    : playing ? 'The coach is speaking'
    : phase === 'done' ? 'Interview finished'
    : phase !== 'live' ? 'Ready when you are'
    : thinking ? 'Thinking'
    : !progress || progress.exchange === 0 ? 'Say hello to begin'
    : 'Your turn';

  const exit = () => {
    leave();
    router.push('/interview');
  };

  return (
    <div className="fixed inset-0 z-10 overflow-auto bg-stage text-surface">
      {/* The spotlight is the room's only motion: it breathes while thinking and lifts with your voice. */}
      <div
        ref={spotlight}
        aria-hidden
        className={`pointer-events-none fixed inset-0 transition-opacity duration-700 motion-reduce:transition-none ${thinking ? 'animate-pulse motion-reduce:animate-none' : ''}`}
        style={{
          background: 'radial-gradient(ellipse 60% 55% at 50% 30%, rgb(242 179 61 / 0.22), transparent 70%)',
          opacity: playing ? 1 : yourTurn ? 'calc(0.45 + var(--level, 0) * 0.55)' : 0.35,
        }}
      />

      <div className="relative mx-auto flex min-h-full max-w-2xl flex-col px-6 py-6">
        <div className="flex items-baseline justify-between gap-4">
          <p className="font-mono text-sm text-amber">
            {progress && progress.questionCount > 0 ? `Question ${progress.questionIndex + 1} of ${progress.questionCount}` : 'CALLBACK'}
          </p>
          <button type="button" onClick={exit} className="text-sm underline underline-offset-4">
            Leave
          </button>
        </div>

        <div className="flex flex-1 flex-col justify-center gap-6 py-10">
          <p role="status" className="flex items-center gap-2 font-mono text-sm uppercase tracking-widest text-amber">
            {yourTurn && <span aria-hidden data-listening className="size-2 rounded-full bg-amber" />}
            {status}
          </p>
          <Caption text={reply} className="font-serif text-2xl leading-relaxed" />
          {heard && <p className="text-surface/70">We heard: {heard}</p>}
          {phase === 'idle' && !problem && (
            <p className="text-surface/70">
              Use headphones if you can. Say hello first: the coach waits for you, then asks the first question. Pause when you have finished an answer.
            </p>
          )}
          {phase === 'live' && progress && progress.exchange > 0 && !pending && !state.heard && reply && yourTurn && (
            <p className="text-surface/70">Picking up where you left off. Answer when you are ready.</p>
          )}

          {phase === 'live' && errors > 0 && errors < MANY_ERRORS && (
            <p role="alert" className="border-l-2 border-amber pl-3">That did not go through. Your place is kept, so say your answer again.</p>
          )}
          {phase === 'live' && errors >= MANY_ERRORS && (
            <div role="alert" className="border-l-2 border-amber pl-3">
              <p>The model may be unavailable right now. Your interview is saved for 48 hours.</p>
              <p className="mt-1 text-surface/70">Try your answer again in a little while, or leave and come back later.</p>
              <button type="button" onClick={reconnect} className="mt-2 underline underline-offset-4">Reconnect</button>
            </div>
          )}
          {problem && <p role="alert" className="border-l-2 border-amber pl-3">{problem}</p>}
        </div>

        <div className="pb-4">
          {phase === 'idle' && <StageButton onClick={start}>Start interview</StageButton>}
          {phase === 'dropped' && <StageButton onClick={reconnect}>Reconnect</StageButton>}
          {phase === 'refused' && <StageButton onClick={exit}>Back to question sets</StageButton>}
          {phase === 'done' && (
            <>
              <p className="mb-3 text-surface/70">Feedback takes a few moments to appear.</p>
              <Link href="/history" className="inline-block bg-amber px-5 py-2.5 text-ink">See your history</Link>
            </>
          )}
          {phase === 'live' && <p className="text-sm text-surface/70">{yourTurn ? 'Your microphone is live.' : 'Your microphone is muted for now.'}</p>}
        </div>
      </div>
    </div>
  );
}

function StageButton(props: React.ButtonHTMLAttributes<HTMLButtonElement>) {
  return <button type="button" {...props} className="bg-amber px-5 py-2.5 text-ink" />;
}
