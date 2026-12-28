# CallBack — AI interview coach

## What this is
Single-user (candidate-facing) product. Flow: candidate submits a job
description + resume → gets a compatibility score with a visible
breakdown (not a black-box percentage) → gets grounded resume tweak
suggestions → gets JD/role/company-specific interview questions → runs a
voice-based mock interview → gets a feedback summary.

No recruiter-facing side. No job-posting workflow. Everything is scoped
to one user's session.

## Stack decision (final)
**Full Java. No Python anywhere in this project.**

- Java 21, Spring Boot 3, multi-module Maven.
- **Spring AI** for all text-based AI integration: chat completions,
  embeddings, vector store (pgvector), RAG, function/tool calling,
  observability via the Advisor mechanism.
- **Self-hosted Whisper (whisper.cpp server mode) and Piper (server
  mode)** for STT/TTS, run as sidecar processes alongside Postgres/Redis
  in docker-compose. Called from Java via WebClient/Reactor over
  HTTP/WebSocket — same pattern as calling any external API, just
  pointed at localhost. No per-request cost, no Python wrapper written.

### Why this combination, if asked in an interview
- Chose Java + Spring AI deliberately over Python + FastAPI/LangChain:
  committed to Java long-term, and getting hands-on with Spring AI early
  is a bet on where enterprise Java is heading for AI integration —
  most orgs with existing Java systems want to add AI without
  introducing a second language and deployment pipeline.
- Evaluated LangChain4j as the alternative (more mature, broader
  integration coverage, `AiServices` pattern is elegant) — chose Spring
  AI anyway for tighter Spring DI/config alignment and because the
  framework-adoption bet was the actual goal, not "most features today."
- Spring AI has no speech abstraction (`ChatModel`/`EmbeddingModel`/
  `VectorStore` exist; nothing for audio). Rather than reintroduce Python
  to cover that gap, built the voice pipeline directly with WebClient +
  Reactor against self-hosted model servers. This is the harder, more
  advanced part of the project — reasoning about backpressure and
  streaming manually, not a framework doing it invisibly.
- Self-hosted over a hosted STT/TTS API (OpenAI, Deepgram, ElevenLabs):
  avoids per-request billing entirely; tradeoff is these are less
  latency-optimized for real-time streaming than a purpose-built API
  like Deepgram. Do an early latency spike (see Build order) before
  committing the full voice-orchestrator design around it. Fallback if
  self-hosted streaming latency is too rough: hosted API for STT only,
  keep Piper self-hosted for TTS.

## Architecture

### Java services (Spring Boot 3, Java 21, multi-module Maven)
Repo root `CallBack/` is the Maven parent. Each service is its own
module with its own `pom.xml`, runnable independently via
`mvn spring-boot:run`.

- **auth-service** — user accounts, JWT issuance, login/register.
  *In progress: registration endpoint, User entity/repository, health
  check. JWT login endpoint not yet built.*
- **jd-resume-service** — stores job descriptions and resume metadata.
  Resume files go to object storage; this service holds references +
  parsed metadata pointers.
- **compatibility-service** — Spring AI RAG pipeline: embeds JD +
  resume, computes score breakdown (skills overlap, experience match,
  keyword/ATS coverage, semantic similarity via pgvector), generates
  grounded tweak suggestions via function-calling, conditioned on the
  actual score breakdown — not generic advice.
- **question-service** — generates interview questions from JD + role +
  company context via Spring AI chat model calls.
- **voice-orchestrator** — the real-time pipeline: streaming audio in →
  WebClient call to self-hosted Whisper → LLM turn logic (Spring AI,
  decide: follow-up question or advance) → WebClient call to self-hosted
  Piper → stream audio back to client. Built on WebFlux/Reactor. This is
  the hardest and most differentiated service — treat it as its own
  subsystem, not a thin wrapper.
- **session-history-service** — stores interview sessions, transcripts,
  question sets, feedback summaries. Read-heavy once a session ends.
- **usage-service** — usage limits / subscription tier (optional, add
  later if a freemium angle is worth building).
- **gateway** — single entry point for the frontend. Routes REST calls
  to the services above and proxies/passes through WebSocket traffic to
  voice-orchestrator. Spring Cloud Gateway.

### Model-serving sidecars (not Java, not part of the app —
### infrastructure, same category as Postgres/Redis)
- **whisper.cpp**, running in server mode, in its own container.
- **Piper**, running in server mode, in its own container.
Both called from voice-orchestrator via WebClient. No custom wrapper
code written around them.

### Data layer
- **PostgreSQL** — relational data (users, JD/resume metadata, sessions,
  transcripts, feedback).
- **pgvector** — embeddings for compatibility scoring, via Spring AI's
  `PgVectorStore`. Lives alongside Postgres rather than a separate
  vector DB (simplest option, revisit only if scale demands it).
- **Redis** — cache + live WebSocket session state, so any
  voice-orchestrator instance can resume a session if one restarts.
- **Object storage** (S3-compatible / MinIO locally) — resume files,
  interview audio recordings.
- **Kafka** — decouples slow work from the request path: resume
  parsing/scoring pipeline, audio-processing events. Not used for
  anything that needs a synchronous response.

## Concepts to deliberately go deep on (this is what makes the resume
## line hold up under interview questions, not just name-drop the stack)
- RAG via Spring AI's `VectorStore` abstraction, pgvector-backed.
- Function/tool calling — LLM calls a structured tool (e.g.
  `getScoreBreakdown`) rather than free-texting a score.
- Streaming chat responses (Spring AI) paired with WebFlux for the voice
  pipeline — reactive, backpressure-aware, not just request/response.
- Observability on AI calls via Spring AI's Advisor mechanism — token
  usage and latency per request.
- Manually reasoned backpressure/streaming coordination in
  voice-orchestrator (audio in, transcript out, LLM call, audio out) —
  the part Spring AI doesn't cover, built deliberately rather than
  avoided.

## Conventions
- REST controllers stay thin — business logic lives in the service
  layer, not controllers.
- Use Java records for DTOs, not plain classes.
- Entities use JPA with explicit column mappings, not implicit defaults.
- Specific exceptions over generic ones (e.g.
  `EmailAlreadyRegisteredException`, not a bare `RuntimeException`).
- Passwords hashed (BCrypt) before persistence, never stored plain.
- Request DTOs validated with Bean Validation (`@Valid`, `@NotBlank`,
  `@Email`, etc.), not manual null-checks.
- Every AI-generated output (score, suggestion, question) should be
  explainable — no feature shows a bare number or suggestion with no
  visible reasoning behind it.
- No service reaches directly into another service's database — calls
  go through the gateway or defined REST/event contracts.

## Build order (don't parallelize services — build depth, not breadth)
1. **auth-service** — registration done (BCrypt hashing, Bean Validation,
   409 on duplicate email, all confirmed correct). Currently building:
   JWT login (JwtService, CustomUserDetailsService, SecurityConfig with
   AuthenticationManager + stateless SecurityFilterChain,
   JwtAuthenticationFilter, LoginRequest/Response, a protected `/auth/me`
   to verify the filter chain). Known follow-ups, not blocking: extract
   PasswordEncoder to a proper `@Bean` instead of `new` inside
   UserService; consider UUID over sequential Long for User id before
   it's referenced elsewhere (not urgent, cheap to fix now while only
   one service depends on it).
2. jd-resume-service — wired to auth, basic CRUD.
3. **Early spike:** test self-hosted whisper.cpp server-mode live
   transcription latency before designing voice-orchestrator around it.
4. compatibility-service — score breakdown + tweak suggestions (RAG +
   function calling).
5. question-service.
6. voice-orchestrator — informed by the spike in step 3.
7. session-history-service.
8. gateway wiring everything together.
9. Containerize with docker-compose (incl. whisper.cpp/Piper sidecars).
   Kubernetes/observability only if time remains — a polished
   working MVP beats a sprawling half-built one.

## Non-goals (don't build unless explicitly revisited)
- No recruiter dashboard, no job-posting workflow, no multi-tenant
  company accounts.
- No admin panel beyond what's needed for your own debugging.
- No Python anywhere in this project.
