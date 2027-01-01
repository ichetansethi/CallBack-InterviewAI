# CallBack

[![CI](https://github.com/ichetansethi/CallBack-InterviewAI/actions/workflows/ci.yml/badge.svg)](https://github.com/ichetansethi/CallBack-InterviewAI/actions/workflows/ci.yml)

Mock-interview practice as a set of Spring Boot services. Upload a job description and a resume,
get a compatibility analysis and a tailored question set, then take a spoken interview over a
WebSocket. The interviewer model runs on Groq, and the embeddings, speech-to-text and text-to-speech
run locally.

## What it does

You give CallBack a job description and your resume. It tells you how well they match and whether the role is worth applying for, then lets you practise the interview out loud.

1. **Upload** a job description and a resume (PDF or DOCX).
2. **Compatibility check.** Four scores (skills overlap, experience match, keyword coverage, semantic similarity), an overall score and a verdict, with the gaps listed as the reason:
   - green, **strong match**: apply
   - blue, **average match**: rewrite your resume first, using the suggestions as a checklist
   - red, **low match**: skip this role
3. **Tailored questions.** Seven questions (3 technical, 2 behavioral, 2 role-specific) grounded in the job description and in your gaps, each with the reason it was asked.
4. **Voice interview.** The coach asks, you answer out loud, it follows up (at most twice per question) and ends after the last question.
5. **Feedback.** A transcript and per-question feedback, kept in your history.

![Compatibility result](docs/screenshots/compatibility.png)
![Interview room](docs/screenshots/interview-room.png)
![Feedback](docs/screenshots/feedback.png)

## Architecture

```mermaid
flowchart LR
    B[Browser<br/>Next.js] -->|REST| G[Gateway<br/>JWT, rate limit]
    B -->|WebSocket audio| G
    G --> AU[auth-service]
    G --> JD[jd-resume-service]
    G --> CO[compatibility-service]
    G --> QU[question-service]
    G --> SH[session-history-service]
    G --> VO[voice-orchestrator]

    VO --> WH[whisper.cpp<br/>speech to text]
    VO --> PI[Piper<br/>text to speech]
    VO --> GQ[Groq<br/>gpt-oss-120b]
    CO --> GQ
    QU --> GQ
    SH --> GQ
    CO --> OL[Ollama<br/>embeddings]

    VO -->|session state| RD[(Redis)]
    G -->|rate limits| RD
    VO -->|session-completed| K[[Kafka]]
    K --> SH
    CO -->|analysis-requested| K
    K --> CO

    AU --> PG[(Postgres<br/>one database per service,<br/>pgvector)]
    JD --> PG
    CO --> PG
    QU --> PG
    SH --> PG
```

Everything runs in Docker Compose (14 containers). Only the gateway is published to the network.

## Engineering decisions

- **Java end to end.** Spring Boot 3 and Spring AI, multi-module Maven. Speech runs on self-hosted whisper.cpp and Piper servers called over HTTP, so no paid speech API and no Python application code.
- **Tokens are checked by every service, but only one can sign them.** RS256: auth-service holds the private key (a Docker secret, never in an image) and every other service verifies with a shared public key. A compromised service cannot forge a token.
- **Turn-taking is utterance based.** whisper.cpp's server is batch-only, so the voice orchestrator detects the end of speech, sends one complete utterance, and pipes the model's reply into Piper sentence by sentence so audio starts before the reply is finished.
- **The interview rules are code, not prompts.** A pure function decides which actions a turn may take (follow-up, advance or end). The model is given only those options, and an answer outside them is rejected and retried, never rewritten. The last question's answer always ends the interview.
- **Slow work is off the request path.** Compatibility analysis is asynchronous (202 plus polling) over Kafka with a dead-letter topic. Session persistence and feedback run from a `session-completed` event.
- **Every AI output explains itself.** Scores come with the gaps behind them, questions with their rationale, and suggestions may only reframe what the resume shows: a deterministic check replaces any suggestion that claims years or technology the resume never mentions.
- **Fit inside a free model budget.** An analysis takes 3 model calls: one batched judgment for all requirements instead of a vote per requirement. A "supported" verdict counts only if the quoted evidence really is in the resume evidence.
- **No raw audio is kept.** Audio is transcribed per utterance and discarded. Only the transcript is stored.
- **Schema is owned by migrations.** Flyway baselines per service, with Hibernate set to validate only.

## Measured numbers

Measured on a MacBook, the Docker Compose stack, Groq `openai/gpt-oss-120b`:

- Reply time is about 4.3 s at the median from the end of a pause to the first reply audio (2026-11-29), plus 1.5 s of silence that ends a turn. Whisper on CPU in Docker is the largest share.
- A 14-exchange interview uses about 20 to 22k tokens.
- A clean clone builds and starts in about 7.5 minutes (2026-11-29).
- 60+ test classes; CI runs the tests that need no external services, plus the frontend lint and type check.

## Known limitations

- **Groq's free tier** allows about 10 requests a minute and 100 a day for the model used, which is a few full sessions a day. When it runs out a turn answers "could you repeat that?" and nothing is lost.
- Speech-to-text uses a small English model on CPU, so technical terms are sometimes misheard ("idempotent" as "item potent"), and a reply takes a few seconds.
- The WebSocket carries the token in its URL, because browsers cannot set headers on it. Rejections after the upgrade use a close code, not an HTTP status.
- Single instance of every service, and single-node Kafka and Postgres. It is built to scale out (stateless services, session state in Redis) but has not been run that way.
- Tested in Chrome only. Runs locally; not deployed.

## Quickstart

This brings up the whole stack from a fresh clone. Every step below was checked on 2026-11-29 by a
clean-clone test: a new clone, these exact steps, and the checks under
[Verify it's working](#verify-its-working). The first build takes about 7–8 minutes.

### You need

- Docker with Compose v2 (`docker compose`)
- `openssl` and `bash` (for the key script)
- A [Groq](https://console.groq.com) API key
- Free host ports: **8080** (gateway), **5436** (Postgres), **6379** (Redis) and **9092** (Kafka).
  Postgres, Redis and Kafka bind to `127.0.0.1` only. See
  [Port already in use](#port-already-in-use) if one of them is taken.

The Java services build inside Docker, so you don't need a local JDK or Maven to run the stack.

### Steps

```bash
git clone <this repo's URL> callback && cd callback

cp .env.example .env            # then set GROQ_API_KEY=... in .env
scripts/generate-keys.sh        # RSA key pair for signing and checking JWTs

docker compose up --build -d
```

`generate-keys.sh` writes the private key to `auth-service/src/main/resources/keys/` and the
public key to `common-security/src/main/resources/keys/`. Both are gitignored. The private key is
given to auth-service as a Compose secret and is never built into an image. If you regenerate the
keys later (`--force`), rebuild the images with `docker compose build`, because the public key is
built into every service.

### What starts

| Service | Purpose | Reached at |
|---|---|---|
| gateway | Single entry point: routing, JWT checks, rate limits | `localhost:8080` |
| auth-service | Register and log in; issues JWTs | via gateway: `/auth/**` |
| jd-resume-service | Stores job descriptions and resumes | via gateway: `/jd/**`, `/resumes/**` |
| compatibility-service | Scores a resume against a JD (pgvector + Groq) | via gateway: `/compatibility/**` |
| question-service | Generates interview question sets (Groq) | via gateway: `/questions/**` |
| session-history-service | Stores completed interviews | via gateway: `/sessions/**` |
| voice-orchestrator | The spoken interview over a WebSocket | via gateway: `/voice/**` |
| postgres (pgvector) | One database per service, created on first start | `127.0.0.1:5436` |
| kafka, redis | Events between services; live session state | `127.0.0.1:9092`, `127.0.0.1:6379` |
| ollama + ollama-pull | `nomic-embed-text` embeddings (pulled on first start) | internal only |
| whisper, piper | Speech-to-text and text-to-speech, CPU only | internal only |

Each service creates its own tables with Flyway on startup.

## Verify it's working

These are the checks the clean-clone test runs.

```bash
# 1. Everything is up, and ollama-pull has exited with code 0
docker compose ps -a

# 2. The embedding model is pulled, and there is one database per service
docker compose exec ollama ollama list               # nomic-embed-text
docker compose exec postgres psql -U callback_admin -d postgres -Atc \
  "select datname from pg_database where datname like 'callback\_%' and datname <> 'callback_admin'"
# callback_auth, callback_jdresume, callback_compatibility, callback_question, callback_session

# 3. The vector table has 768-dimension embeddings
docker compose exec postgres psql -U callback_admin -d callback_compatibility -c '\d vector_store'
# embedding | vector(768)

# 4. Each service with a database ran its migration
docker compose logs auth-service | grep 'Migrating schema "public" to version'
#   (same for jd-resume-service, compatibility-service, question-service, session-history-service)
```

5. Register, log in and create a job description through the gateway. If the last call returns
   201, the generated keys match. A 401 means they don't: regenerate the keys and rebuild.

```bash
curl -s -X POST localhost:8080/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"me@example.com","password":"a-long-password"}'          # 201

TOKEN=$(curl -s -X POST localhost:8080/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"me@example.com","password":"a-long-password"}' | sed 's/.*"token":"\([^"]*\)".*/\1/')

curl -s -o /dev/null -w '%{http_code}\n' -X POST localhost:8080/jd \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"role":"Backend Engineer","rawText":"Java 21, Spring Boot, Kafka, PostgreSQL."}'   # 201
```

## Frontend

With the stack up, run the web app:

```bash
cd frontend
npm ci
cp .env.example .env.local
npm run dev                 # http://localhost:3000
```

It needs Node 22. See [frontend/README.md](frontend/README.md) for the screens, the example-data
switch and the token-storage tradeoff.

## Cost and latency

Every model call logs one `llm_usage` line (feature, model, outcome, tokens, duration), and every
spoken turn logs one `voice_turn` line with its stage timings. Neither ever contains prompt,
transcript or reply text. To see them:

```bash
docker compose logs compatibility-service voice-orchestrator session-history-service | grep -E 'llm_usage|voice_turn'
```

Measured on 2026-11-29 (Groq `openai/gpt-oss-120b`, the Compose stack on a Mac):

- **A 14-exchange interview costs about 20–22k tokens.** That's about 18k for the turn decisions
  (one call per exchange, 1.1–1.8k tokens each, growing as the conversation gets longer) plus
  2.5–4.5k for the feedback at the end. A 22-exchange interview came to about 38k.
- **One compatibility analysis is 3 model calls** (4 Groq requests): extract the requirements,
  judge them all in one batch, and score. On 2027-01-01 three analyses of a JD that yielded 11–13
  requirements used about 6.9–7.3k tokens each.
- **Reply time is about 4.3 s** (median) from the end of the candidate's pause to the first reply
  audio, plus the 1.5 s of silence that ends a turn. Of that, about 2.3 s is speech-to-text
  (whisper on the CPU in Docker), 1.0 s is the Groq call and 0.8 s is text-to-speech for the first
  sentence. Running whisper natively on the host (see below) is the biggest saving.

Groq's free tier has per-minute and per-day token limits, so a few interviews and analyses in one
day can use up the daily allowance. When that happens, a turn gets a "could you repeat that?" reply
and nothing is lost from the interview, but feedback for an interview that ends then may not be
generated.

## Troubleshooting

### Port already in use

If something on your machine already uses 6379 or 9092 (a local Redis, another project's Kafka),
stop it, or keep an override file outside the repo that stops Redis and Kafka publishing to host
ports. The services reach them over the Compose network either way.

```yaml
# ports-override.yml
services:
  redis:
    ports: !reset []
  kafka:
    ports: !reset []
```

```bash
docker compose -f docker-compose.yml -f ports-override.yml up --build -d
```

### Faster speech and embeddings on a Mac

Docker on macOS has no GPU access, so whisper, piper and Ollama run on the CPU. Speech-to-text is
about 10× slower than whisper.cpp running natively on the host. To use host services instead, set
`WHISPER_BASE_URL`, `PIPER_BASE_URL` or `OLLAMA_BASE_URL` in `.env`.
`OLLAMA_BASE_URL=http://host.docker.internal:11434` points at the host's Ollama.

## Stopping and resetting

```bash
docker compose down        # stop; data is kept in named volumes
docker compose down -v     # stop and delete all data (databases, Kafka log, pulled model)
```

## More

Each module's `ARCHITECTURE.md` explains how it works and why it was built that way. Start with
`voice-orchestrator/ARCHITECTURE.md` for the interview pipeline.
