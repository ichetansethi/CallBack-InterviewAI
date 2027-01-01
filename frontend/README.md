# CallBack frontend

Next.js 16 (App Router), React, TypeScript, Tailwind and TanStack Query. It talks to the gateway
directly from the browser. Start the backend first (see the [root README](../README.md#quickstart)).

```bash
npm ci
cp .env.example .env.local   # NEXT_PUBLIC_API_BASE, default http://localhost:8080
npm run dev                  # http://localhost:3000
```

The gateway only accepts browser requests from ports 3000 and 5173.

Checks: `npm run lint`, then `npx next typegen && npx tsc --noEmit --incremental false`, then
`npm run build`.

## Screens

| Path | What it does |
|---|---|
| `/signin`, `/register` | Account |
| `/documents` | Job descriptions and resume upload (PDF or DOCX, up to 5 MB) |
| `/compatibility` | Resume against a job description: scores and suggested changes |
| `/questions` | Question sets, with the reason for each question |
| `/interview` | The spoken interview. Use headphones |
| `/history` | Transcripts and feedback of finished interviews |

## Example data

`USE_FIXTURES` in `src/lib/fixtures.ts` is **off**, so the app uses the real backend. Set it to
`true` while the model quota is used up: starting an analysis and generating questions then return
the sample JSON from [the API contract](../docs/API_CONTRACT.md) without calling the model, and
history shows one example interview beside your real ones. You need it off to interview, because
an interview needs a real question set.

## Worth knowing

- **The login token is kept in `localStorage`**, so any script injected into the page could read
  it. An `HttpOnly` cookie would prevent that but needs backend support. The interview WebSocket
  also takes the token in its URL, so it can show up in server logs.
- The backend has no list of analyses, so their ids are remembered per account in the browser.
- The interview is half-duplex: the microphone sends silence while the coach thinks or speaks.
- Only Chrome has been used to check the screens.

Design decisions and progress are in [FRONTEND_NOTES.md](FRONTEND_NOTES.md).
