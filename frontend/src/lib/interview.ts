// What the interview room shows, as a pure function of what the server and the audio do.
// Frames and close codes: docs/API_CONTRACT.md §9.

// A finished interview takes a moment to show up in history, which checks again if one just ended.
let endedAt = 0;
export const markEnded = () => {
  endedAt = Date.now();
};
export const lastEnded = () => endedAt;

export type Progress = { exchange: number; questionIndex: number; questionCount: number; followUps: number };

export type ServerFrame =
  | { type: 'session' }
  | ({ type: 'progress'; lastReply: string | null } & Progress)
  | { type: 'state'; state: 'thinking' | 'listening' }
  | ({ type: 'turn'; heard: string; reply: string; action: string } & Progress)
  | { type: 'error'; message: string };

export type InterviewState = {
  /** idle: not connected. done: the coach ended it (1000). dropped: it can be resumed. */
  phase: 'idle' | 'connecting' | 'live' | 'done' | 'dropped' | 'refused';
  thinking: boolean;
  playing: boolean;
  progress: Progress | null;
  reply: string | null;
  heard: string | null;
  /** A turn is not saved until "listening" follows it. An "error" throws it away. */
  pending: { heard: string; reply: string; progress: Progress } | null;
  /** Failed turns in a row. */
  errors: number;
  problem: string | null;
};

export const initialState: InterviewState = {
  phase: 'idle',
  thinking: false,
  playing: false,
  progress: null,
  reply: null,
  heard: null,
  pending: null,
  errors: 0,
  problem: null,
};

export type InterviewEvent =
  | { type: 'connect' }
  | { type: 'open' }
  | { type: 'frame'; frame: ServerFrame }
  | { type: 'playing'; playing: boolean }
  | { type: 'closed'; code: number }
  | { type: 'failed'; problem: string }
  | { type: 'reset' };

const progressOf = ({ exchange, questionIndex, questionCount, followUps }: Progress): Progress => ({
  exchange,
  questionIndex,
  questionCount,
  followUps,
});

const commit = (state: InterviewState): InterviewState =>
  state.pending
    ? { ...state, progress: state.pending.progress, reply: state.pending.reply, heard: state.pending.heard, pending: null, errors: 0 }
    : state;

function onFrame(state: InterviewState, frame: ServerFrame): InterviewState {
  switch (frame.type) {
    case 'progress':
      return { ...state, progress: progressOf(frame), reply: frame.lastReply };
    case 'state':
      // "listening" with no turn before it means no speech was heard: just carry on.
      return frame.state === 'thinking' ? { ...state, thinking: true } : { ...commit(state), thinking: false };
    case 'turn':
      return { ...state, pending: { heard: frame.heard, reply: frame.reply, progress: progressOf(frame) } };
    case 'error':
      return { ...state, pending: null, thinking: false, errors: state.errors + 1 };
    default:
      return state; // "session", and any type added later
  }
}

export function reduce(state: InterviewState, event: InterviewEvent): InterviewState {
  switch (event.type) {
    case 'connect':
      return { ...initialState, phase: 'connecting' };
    case 'open':
      return { ...state, phase: 'live' };
    case 'frame':
      return onFrame(state, event.frame);
    case 'playing':
      return { ...state, playing: event.playing };
    case 'closed':
      if (event.code === 1000) return { ...commit(state), phase: 'done', thinking: false };
      if (event.code === 1008) {
        return { ...state, phase: 'refused', thinking: false, problem: 'The interviewer could not open this question set.' };
      }
      return { ...state, phase: 'dropped', pending: null, thinking: false, problem: 'The connection dropped. Your place is kept.' };
    case 'failed':
      return { ...initialState, problem: event.problem };
    case 'reset':
      return initialState;
  }
}
