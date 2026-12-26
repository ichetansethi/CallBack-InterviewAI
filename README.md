# CallBack

[![CI](https://github.com/ichetansethi/CallBack-InterviewAI/actions/workflows/ci.yml/badge.svg)](https://github.com/ichetansethi/CallBack-InterviewAI/actions/workflows/ci.yml)

Mock-interview practice as a set of Spring Boot services. Upload a job description and a resume,
get a compatibility analysis and a tailored question set, then take a spoken interview over a
WebSocket. The interviewer model runs on Groq, and the embeddings, speech-to-text and text-to-speech
run locally.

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

It needs Node 22. Analysis and question generation currently show example data; see
[frontend/README.md](frontend/README.md) for that switch, the screens and the token-storage tradeoff.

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
- **One compatibility analysis costs roughly 27–37k tokens** for a JD with 12 requirements: about
  600 to extract the requirements, 3 judging calls per requirement at about 700–940 tokens each,
  and 1–2k to score. This is an estimate from per-call measurements, not yet a full end-to-end run;
  analyses grow with the number of requirements in the JD.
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
