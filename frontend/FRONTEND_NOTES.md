# CallBack frontend notes

Running log for the frontend. Read this first in a new chat. Source of truth for the API is `docs/API_CONTRACT.md`; the plan is `FRONTEND_PLAN.md` (not in the repo).

## Stack (confirmed 2026-11-29)
Next.js (App Router, TypeScript, `src/` dir) + Tailwind + TanStack Query. Runs locally with `npm run dev` on :3000 against the Docker stack; not deployed. Optional last step: add to `docker-compose.yml`.

## Phase 0 decisions
1. **Audio to server:** raw PCM s16le, 16 kHz, mono, no WAV header, frames <= 64 KB (send 3,200 bytes = 100 ms). Stream continuously, silence included.
2. **Server to client:** binary WAV (one sentence per frame, read the sample rate from the header) and JSON text frames with `type`: `session`, `progress`, `state` (thinking/listening), `turn`, `error`. The text frames were only tested with stubs when the contract was written; the voice spike is their first live check. Unknown frame types must be ignored, not crash.
3. **CORS:** already configured on the gateway for localhost:3000 and :5173 (GET/POST/OPTIONS). Call `http://localhost:8080` directly via `NEXT_PUBLIC_API_BASE`. No Next.js proxy.
4. **Token:** stored in `localStorage` (XSS tradeoff; note in README). The WebSocket needs it in the URL regardless, so it appears in logs. A 401 clears it and goes to sign in.
5. **Half-duplex:** while the coach speaks, send zero-filled frames instead of mic audio (never stop sending). Test in Chrome for echo.
6. **Live text in the interview room:** use the new `progress`/`turn` frames: "Question N of M", `reply` captions, a "We heard" line from `heard` (can be wrong), `lastReply` on resume. A `turn` is uncommitted until `state: listening` follows; discard it on `error`. No backend change needed.
7. **Not built (no backend):** Skip question, Next question, overall score ring, partial live transcript.
8. **Client-side workarounds:** list endpoints have no ordering, so sort by date client-side. No analysis list endpoint, so keep analysis ids in the browser. 400s name no field, so validate on the client. Registering does not log in, so log in right after.

## Status
- [x] Phase 0: contract read, decisions above.
- [x] Next.js app scaffolded in `frontend/`, `@tanstack/react-query` installed, `.env.example` / `.env.local` added.
- [x] Design direction approved 2026-11-29: Paper #F4EFE6, Ink #1E1B18, Chalk #857C70, Curtain #5B1F2A, Brass #B88A3E, Stage #14110F. Source Serif 4 (headings, coach captions), IBM Plex Sans (UI), IBM Plex Mono (numbers). Quiet backstage app, dark stage interview room, spotlight is the only motion. Left 'call sheet' step rail, single reading column, thin rules instead of cards.
- [~] Phase 1: voice spike written (`src/app/spike/page.tsx`, `public/pcm-worklet.js`). Type check and lint pass. NOT yet run in a browser: owner must test one full interview in Chrome.
  Run: `cd frontend && npm run dev`, open http://localhost:3000/spike (stack must be up). Sign in/register, pick or 'Create test set', Start interview, say hello first.
  Check: first audio frame log shows the WAV rate; state/progress/turn frames appear (first live test of the text frames); no echo loop; interview ends with close code 1000.
- [x] Phase 2 (2026-12-26): typed API client (`src/lib/api.ts`), token store (`src/lib/session.ts`), sign in and register, guarded `(app)` route group with the call-sheet rail, shared `Loading`/`Notice`/`QueryState` (`src/components/ui.tsx`). Lint, type check and build pass; register, sign in, sign out and refused-token flows checked in headless Chrome against the live stack. The 429 message was not triggered live.
  Chalk on Paper is about 3.6:1, below WCAG AA for small text: revisit in Phase 8.
- [x] Phase 3 (2026-12-26): `/documents`: add a job description, upload a resume (checked first: PDF/DOCX, not empty, 5 MB), both lists newest first, warning when no text could be read from a resume. Lint, type check and build pass; checked in headless Chrome against the live stack.
- [x] Phase 4 (2026-12-26): `/compatibility` (start, earlier analyses) and `/compatibility/[id]` (polls every 4 s, gives up after 10 min; scores, gaps, failed state, "Run it again" = new POST). Analysis ids are kept in localStorage per account. Checked in headless Chrome with example data only: **the live analyze/poll calls have not been run**.
  **Example-data switch: `USE_FIXTURES` in `src/lib/fixtures.ts`** (currently `true`, shows a banner). `/compatibility/example-failed` shows the failed state.
  The API returns no reasoning per score, so each score shows what it measures and the gap list is the explanation.
- [x] Phase 5 (2026-12-26): `/questions` (generate from a JD, adds the newest COMPLETED analysis of that JD known to this browser; list) and `/questions/[id]` (questions with rationale). With `USE_FIXTURES`, only generating is faked; list and detail are live, with `example-…` sets mixed in. **Live generate not run**; a real set's detail page not seen yet.
- [x] Phase 6 (2026-12-26): `/interview` (pick a real set) and `/interview/[id]` (the room; `lib/useInterview.ts` for mic/socket/audio, `lib/interview.ts` for state). `/spike` is removed (see git history); `public/pcm-worklet.js` stays. `/history` is a placeholder.
  Checked in headless Chrome with a fake mic: live server for connect, progress and unknown-set only; turns, errors, drop/resume and ending with a stand-in socket. **No real spoken interview has been run** (not in the spike either).
- [x] Phase 7 (2026-12-26): `/history` and `/history/[id]` (transcript, feedback; polls every 3 s until feedback arrives, gives up 90 s after the interview ended; no polling if there were no answers). Calls are live, with one example interview mixed in under `USE_FIXTURES` (`/history/example-no-feedback` shows the unavailable state). Live list/detail checked with temporary database rows, not with an interview that really ran.
- [x] Phase 8 (2026-12-26): Chalk darkened #857C70 → #6B6359 (3.6:1 was below 4.5:1 on Paper), home page lists the five steps, tab titles, not-found page, create-next-app leftovers removed, `tsconfig.tsbuildinfo` untracked, READMEs written. Lint, typegen + tsc and build pass; browser flows re-run with no console errors.

## Added components and libraries (design pass, 2026-12-26)
| What | Source | Licence |
|---|---|---|
| `button`, `input`, `label`, `tabs`, `dialog`, `sonner`, `progress`, `skeleton` in `src/components/shadcn/`, restyled | shadcn/ui registry, style `radix-nova` (`npx shadcn@latest add`) | MIT |
| `radix-ui`, `sonner`, `tw-animate-css`, `shadcn` (dev, for its CSS) | required by the above (npm) | MIT |
| `class-variance-authority` / `lucide-react` | required by the above (npm) | Apache-2.0 / ISC |
| `motion`, `clsx`, `tailwind-merge` | npm | MIT |

- The `@aceternity` registry is in `components.json`; **no Aceternity component has been added**.
- shadcn variables are mapped to the palette in `globals.css`; class `stage` switches them for dark surfaces. Portals (dialog, toast) render outside it.
- No screen uses the new components yet; `components/ui.tsx` is unchanged.

## Effects (`src/components/effects/`)
**Original implementations**, written from scratch with `motion`. No Aceternity code was copied or paraphrased (its free components have no clear licence, so none were added). All three are still under `prefers-reduced-motion`.
- `Spotlight`: soft drifting light on sign-in; static when motion is reduced.
- `Caption`: coach words fade in within 1.4 s; the full text is in an `aria-live` region at once; instant when motion is reduced.
- `Waiting`: compatibility loading state with elapsed time and "about two minutes"; static dots when motion is reduced.
The interview stage keeps only its existing spotlight.

## Palette (design pass 2, 2026-12-26; replaces the colours in the 2026-11-29 design line above)
Surface #F5F6F8, ink #14161C, stage #0F1117, accent amber #F2B33D (primary buttons with ink text, focus ring, listening dot, rules). Secondary text is a neutral grey "graphite" #565B66. Curtain, brass, chalk and paper are gone. Fonts unchanged.
Amber is never used as small text on the light surface (1.7:1). The amber focus ring has a 1px ink outer edge for the same reason.
Blue, green and red are for verdicts only: `match-strong` #1F9D55, `match-average` #2F6FDE, `match-low` #D93A3A, each with `-tint` and `-text`.
The compatibility result shows the server's `verdict` and `overallScore` (never computed here), always with a label and icon. `/compatibility/example-average` and `example-low` show those layouts with example data.

## Still open
- One interview with a real voice on speakers, without headphones, to check acoustic echo. On 2027-01-01 a full interview ran in Chrome with synthetic speech fed into the mic: turns, feedback and ending (close 1000) passed, and the mic sent silence while the coach spoke.
- The AVERAGE rewrite checklist has not been seen live (the average-match test resume scored LOW on 2027-01-01). `USE_FIXTURES` is off; analyze/poll and question generation passed live that day.
- Browsers other than Chrome are untested.
