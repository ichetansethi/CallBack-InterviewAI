# compatibility-service — Architecture & Design Notes

This document explains what exists in `compatibility-service`, why each piece is built the way
it is, and the reasoning behind the non-obvious decisions. Update this file whenever the
architecture changes — new endpoints, new reliability fixes, changed conventions — so it stays a
reliable map of the service instead of going stale.

## What this service is

Given a job description and a resume (both already stored in `jd-resume-service`), this service
scores how well the resume matches the JD and produces targeted, evidence-grounded suggestions
for closing any gaps. It owns no file storage and no user data beyond its own analysis records —
it fetches JD/resume text over HTTP from jd-resume-service, indexes the resume into a per-resume
RAG index, extracts structured requirements from the JD via an LLM, judges each requirement
against retrieved evidence, and persists the resulting score + suggestions. `question-service`
is a downstream consumer of this service's `GET /compatibility/{id}` (added specifically for it —
see `bb32797`).

Runs on port `8083`, its own Postgres instance on port `5433` on the host (database `callback_compatibility`
— distinct from every other service's DB, per this system's one-database-per-service pattern; in compose
it is a database on the shared `postgres` container). `POST /compatibility/analyze` is asynchronous:
see "Async analysis (Kafka)" below.

## Async analysis (Kafka) — how a request actually flows today

The "Request flow" diagram below is the **pipeline stage**, and it now runs in a Kafka listener, not
in the HTTP request. The request path is short and the slow LLM work is queued:

1. `POST /compatibility/analyze` → `CompatibilityAnalysisService.requestAnalysis(...)` fetches the JD
   and resume text from jd-resume-service (so a bad id or token fails fast, synchronously), saves a
   `CompatibilityAnalysis` row in status `PENDING`, and publishes an `AnalysisRequestedEvent` (ids,
   owner, both texts) to `analysis-requested`, keyed by `ownerEmail`, waiting at most 5s for the ack.
   The controller answers **202 Accepted** with `{analysisId, status}` and a `Location` header.
   If the publish fails the row is marked `FAILED` ("Could not queue analysis") and the caller gets a 503.
2. `AnalysisRequestedListener` consumes one record at a time, `AnalysisStateWriter` moves the row to
   `IN_PROGRESS`, and `AnalysisPipeline` runs the flow below at the pace Groq's token-per-minute cap allows.
   A redelivered event for a `COMPLETED` or `FAILED` row is skipped; one for an `IN_PROGRESS` row (a
   crashed run) runs again from scratch.
3. `GET /compatibility/{id}` returns the row: `status` is `PENDING | IN_PROGRESS | COMPLETED | FAILED`,
   the four scores and `suggestions` are filled only when `COMPLETED`, and `failureReason` explains a
   `FAILED` one (for example, "The AI provider's per-minute rate limit was still hit after retrying;
   submit the analysis again later"). Another user's id is a 404, same as a missing one.

**Failure handling.** The listener catches pipeline failures itself and records them as `FAILED`,
because a redelivery would re-run the whole LLM pipeline against the same token budget. Only what
escapes it (for example the database briefly down) reaches the Kafka error handler:

- `DefaultErrorHandler` with `FixedBackOff(2s, 2 retries)`, then the record is published to
  **`analysis-requested.DLT`** (3 partitions, the same partition number as the original), so it can be
  inspected or replayed instead of vanishing from the log. A record that cannot be deserialized is
  never retried, only dead-lettered, as the raw bytes it arrived as.
- The destination is named explicitly (`.DLT`): the recoverer's default suffix differs between Spring
  Kafka versions and pointed at a topic that did not exist. With broker auto-create off, each send
  then blocked the consumer thread for the producer's 60s metadata wait.
- The dead-letter producer is its own `KafkaTemplate` (value serializer that takes both bytes and
  events) with `max.block.ms` 10s, so an unavailable broker fails in seconds.
- Consumer: `max.poll.records` 1 and `max.poll.interval.ms` 10 min, because one analysis takes 1-2
  minutes; with the defaults a few queued analyses would outlast the poll interval and be redelivered.
- Both topics are created by `KafkaConfig` (the compose broker has auto-create off).

**Groq's per-minute cap is the weak point on this account.** Verified 2026-10-19 through the gateway in
Docker: the first analysis ended `FAILED` with exactly that reason after the retries ran out (HTTP 429 on
`openai/gpt-oss-120b`); the embedding step had already worked. After the bucket drained, the same
request reached `COMPLETED` (scores 92/90/88/86, one suggestion).

## Request flow

```
POST /compatibility/analyze  (Authorization: Bearer <caller-jwt>)
      │
      ▼
JwtAuthenticationFilter (common-security) — populates SecurityContext principal = email
      │
      ▼
SecurityFilterChain.anyRequest().authenticated() check
      │
      ▼
CompatibilityController.analyze(AnalyzeRequest{jdId, resumeId}, HttpServletRequest)
      │   extracts raw Authorization header + currentEmail() from SecurityContext
      ▼
CompatibilityAnalysisService.analyze(jdId, resumeId, ownerEmail, authorizationHeader)
      │
      ├─▶ JdResumeServiceClient.fetchJobDescriptionText(jdId, authHeader)
      │        RestClient GET ${JD_RESUME_SERVICE_URL}/jd/{jdId}/text   (Authorization forwarded verbatim)
      │        ⇒ jdText
      │
      ├─▶ JdResumeServiceClient.fetchResumeText(resumeId, authHeader)
      │        RestClient GET ${JD_RESUME_SERVICE_URL}/resumes/{resumeId}/text
      │        ⇒ resumeText
      │
      ├─▶ RagRetrievalService.indexResumeIfAbsent(resumeId, resumeText)
      │        isIndexed()? similaritySearch(topK=1, similarityThresholdAll(),
      │                        filter "resumeId == '<id>'") — probe query "resume content"
      │        if not indexed:
      │           TokenTextSplitter(chunkSize=40, minChunkSizeChars=20, minChunkLengthToEmbed=5,
      │                              maxNumChunks=500, keepSeparator=true).split(resumeText, {resumeId})
      │           vectorStore.add(chunks)  → embedded via Ollama (nomic-embed-text) → pgvector "vector_store"
      │
      ├─▶ RequirementExtractor.extract(jdText)
      │        ChatClient (Groq via OpenAI-compatible client)
      │          .prompt().system(...).user("JOB DESCRIPTION:\n" + jdText)
      │          .call().entity(RequirementList.class)   ← structured-output extraction, not tool calling
      │        ⇒ List<String> requirements
      │
      ├─ for each requirement:
      │     RagRetrievalService.retrieveEvidence(resumeId, requirement, topK=3)
      │        similaritySearch(query=requirement, topK=3, filter "resumeId == '<id>'")
      │        — NOT filtered by similarity score
      │     ⇒ RequirementEvidence(requirement, evidenceChunks)
      │
      ├─▶ CompatibilityScorer.score(jdText, List<RequirementEvidence>)
      │      judge(): one call for all requirements, strict JSON schema, quotes verified (see below)
      │      collectScores(): one more model call → ScoreBreakdown{skillsOverlap, experienceMatch,
      │                                                              keywordCoverage, semanticSimilarity}
      │
      ├─▶ SuggestionGuard.filter(suggestions, resumeText)   — replaces invented claims, no model call
      │
      ├─▶ new CompatibilityAnalysis(ownerEmail, jdId, resumeId, 4 scores) + one AnalysisSuggestion
      │       per requirement judged unsupported
      ├─▶ CompatibilityAnalysisRepository.save(analysis)   — JPA, cascades AnalysisSuggestion rows
      │
      ▼
201 Created + AnalyzeResponse{id, jdId, resumeId, 4 scores, suggestions[], createdAt}
```

`GET /compatibility/{id}` is the short path: `CompatibilityAnalysisService.getById()` →
`findOwned()` (lookup + ownership check) → `toResponse()`. Both endpoints require a valid bearer
token; only `/health` and `/error` are public.

### Overall score and verdict (`scoring/MatchAssessment.java`)

For a `COMPLETED` analysis `toResponse()` also returns `overallScore` (the rounded average of the four
scores, halves up) and `verdict` (`model/MatchVerdict`): `STRONG` from 75, `AVERAGE` from 50, else
`LOW`, and always `LOW` when `skillsOverlap` is under 40. Both are null for every other status, or if
a score is missing. The thresholds are named constants in `MatchAssessment`.

They are computed on read, with no column and no migration: they are pure functions of stored scores,
so changing a threshold applies to past analyses too. `question-service` reads the same response and
ignores the two fields.

### Ownership pattern

```java
if (!analysis.getOwnerEmail().equals(callerEmail)) {
    // deliberately the SAME exception as "doesn't exist" — mirrors
    // JobDescriptionService.findOwned in jd-resume-service, to avoid leaking existence
    // of another user's analysis.
    throw new CompatibilityAnalysisNotFoundException(id);
}
```
Same not-found-for-both-cases convention used across this system's ownership checks (see
jd-resume-service/ARCHITECTURE.md). Added in `bb32797` specifically so question-service — which
calls `GET /compatibility/{id}` on a caller's behalf — gets the same non-leaking 404 behavior.

### Two identities forwarded per request, on purpose

`CompatibilityController.analyze()` pulls **both** the SecurityContext principal (`currentEmail()`,
used to stamp `ownerEmail` on the locally-created `CompatibilityAnalysis` row) **and** the raw
`Authorization` header off `HttpServletRequest` (forwarded verbatim, including the literal
`Bearer ` prefix, to jd-resume-service). The email is for local ownership bookkeeping; the header
is what lets jd-resume-service run its own ownership check against the same caller. This service
never re-derives or re-checks ownership of the upstream JD/resume itself — it relays identity and
translates upstream failures into local equivalents (jd-resume-service's 404-for-not-owned
becomes `UpstreamNotFoundException` here too).

---

## `client/JdResumeServiceClient.java` + `JdResumeServiceClientConfig.java`

```java
@Bean
public RestClient jdResumeServiceRestClient(RestClient.Builder builder,
                                             @Value("${jd-resume-service.base-url}") String baseUrl) {
    return builder.baseUrl(baseUrl).build();
}
```

- Plain synchronous `RestClient` (not `WebClient`) — this service is a servlet/MVC app; nothing
  in it is reactive, so a blocking client is the natural fit and matches how Spring AI's own
  internal Ollama/Groq calls behave (also synchronous). No explicit connect/read timeout is
  configured — relies on the underlying `ClientHttpRequestFactory`'s defaults.
- Base URL comes from `jd-resume-service.base-url` (`${JD_RESUME_SERVICE_URL:http://localhost:8082}`) — a single
  configured URL, no service discovery. Fine for a fixed local/dev topology; would need
  revisiting for a real multi-instance deployment.
- Error translation is the interesting part — every upstream HTTP failure is mapped to a specific
  local exception rather than propagating raw HTTP client exceptions:

| Upstream response | Local exception | Status |
|---|---|---|
| 404 | `UpstreamNotFoundException` | 404 |
| 401 | `UpstreamUnauthorizedException` | 401 |
| any other 4xx/5xx | `UpstreamServiceException` (message includes the actual upstream status) | 502 |
| network/connection failure | `UpstreamServiceException` | 502 |

  This means a caller of `/compatibility/analyze` sees jd-resume-service's own 404/401 semantics
  pass straight through, while anything else that goes wrong reaching jd-resume-service (it's
  down, times out, 500s) surfaces uniformly as a 502 rather than leaking an internal stack trace
  or a confusing unrelated status code.
- There is no client pointed at question-service from this module — the calling direction is the
  other way (question-service holds a `CompatibilityClient` pointed at
  `compatibility-service.base-url: http://localhost:8083`, forwarding the caller's bearer token
  the same way this service forwards it to jd-resume-service). See
  question-service/ARCHITECTURE.md.

---

## Reliability mechanisms (`scoring/CompatibilityScorer.java`)

This class embodies most of the reliability work referenced in project history — bounded
retries, a hard per-call timeout, quote verification, and rate-limit backoff — all aimed at two
problems: model output is not reliable enough to trust unchecked, and the free-tier API allows 10
requests a minute and 100 a day.

- **Model calls per analysis: 3** (extract requirements, judge them all, score), whatever the number
  of requirements. That is **4 Groq requests**, because the `submitScores` tool call sends its result
  back in a second request. Retries add to it. `AnalysisPipeline` logs one summary line per analysis,
  `modelCalls` and `totalTokens` (`ModelUsage`), failed analyses included.
- **`MAX_ATTEMPTS = 4`** — each of the three calls has its own 4-attempt budget. The judgment call is
  retried whole when the response is unparseable, or lacks, repeats or invents a `requirementIndex`;
  after the last attempt the analysis fails with the usual reasons.
- **`MODEL_CALL_TIMEOUT = Duration.ofSeconds(30)`**, enforced by `callWithTimeout()`, which delegates to
  common-ai's `ModelCallTimeout` (shared daemon thread pool, threads named `model-call`): it
  cancels the call and throws `IllegalStateException` with a `TimeoutException` cause on timeout. The class javadoc explains this guards against a degenerate tool-call
  repetition loop that a smaller local model could fall into, since Spring AI's own tool-execution
  loop has no built-in round cap. The model has since moved to Groq's `openai/gpt-oss-120b`, but
  the timeout stays as defense-in-depth — a cheap guarantee against a hang regardless of which
  model is behind the client. It was not raised for the batched call: the answer is a few thousand
  tokens at most, which Groq produces in seconds.
- **`backoffBeforeRetry(failure)`** — sleeps **12000ms** if the failure text contains `"429"` or
  `"rate_limit"` (case-insensitive), else **300ms**. This is specifically tuned for Groq's
  free-tier rate limit (30 requests/minute): a short backoff for a transient/unrelated failure,
  a much longer one so a retry loop doesn't immediately re-hit the same rate-limit window.
- **One batched judgment.** Batched judgment was **rejected on small local models**, which sometimes
  flagged a well-evidenced requirement and missed the real gap, so each requirement was judged alone,
  three times, by majority (about 35 requests an analysis, most of a day's 100). It is **re-adopted
  with `gpt-oss-120b` because of the request budget**, with the quote check below as the guard.
  Output is a strict JSON schema (as in voice-orchestrator's `TurnDecisionService`):
  `{requirementIndex, supported, evidenceQuote, suggestion}` per requirement.
- **Quote verification.** `supported = true` counts only if `evidenceQuote` appears in that
  requirement's evidence, ignoring case and whitespace. Otherwise it is a gap, logged by number only.
  It catches invented or borrowed evidence; it does not catch a real quote that fails to support the
  requirement, or a wrong "unsupported".
- **Input budget.** Per requirement the top 2 chunks (retrieval still fetches 3), each at most 300
  characters and together at most 10,000 across all requirements; requirement text at most 200. A
  normal job description comes to 2,000-3,000 input tokens (the free tier allows 8,000 a minute); the
  measured figure is logged. The number of requirements is not capped. The scoring call gets the same
  trimmed evidence, and the whole job description.
- **Suggestions may not invent experience.** The judge's system prompt (and the tool parameter's
  description) allow only reframing or emphasising what the evidence shows; anything else is "not
  shown in your resume", to be added only if true, or built. No sample bullets, no years.
  `SuggestionGuard` then checks the result against the **whole** resume text, with no model call, and
  drops a suggestion that (a) claims years ("at least N years", "N+ years", or "N years of
  experience" with a number the resume does not state), or (b) is written as the candidate's own work
  (first person, or a sample bullet opening with a past-tense verb) and names a technology the resume
  does not mention. Each drop is logged with the resume id, position and reason, never the text.
  The gap stays listed, with the plain "not shown in your resume" text instead.
  Limit: technologies come from a fixed list.
- **A gap always has a suggestion**: a blank one is replaced with the "not shown in your resume" text.
- **The scores stay a separate tool call**: `ScoreOnlyRecorder` exposes only `submitScores`, a fresh
  instance per call. They are not merged into the judgment.
- **No embedding-similarity threshold used as a pass/fail gate.** `retrieveEvidence()` applies no
  `similarityThreshold` — only the indexing-check probe query does, and only to answer "has
  anything been indexed at all." `CompatibilityAnalysisService.analyze()` has an explicit comment
  on this: score alone doesn't reliably separate "covered" from "not covered," so the scorer reads
  the raw retrieved text itself and judges from that, rather than trusting a numeric similarity
  cutoff. `CompatibilityAnalysisServiceTest` specifically regression-tests the failure mode this
  guards against: a short resume's top-K retrieval always returns *something*, even for
  requirements it doesn't actually cover, so treating "empty evidence" as the gap signal fails —
  the LLM judge, not retrieval, is what has to catch the gap.
- **No suggestion dedup code**: each requirement number is accepted exactly once, so there is at most
  one suggestion per requirement.

### Empirically-driven model swap

`CompatibilityScorerTest`'s class doc records a real precision ceiling found while this scorer
ran against a local 3B model (llama3.2:3b): it produced false-positive gap flags on well-evidenced
requirements (e.g. "Kubernetes/AWS operations" flagged as unsupported despite clear evidence in
the resume). After moving the chat model to Groq's `openai/gpt-oss-120b`, the same test case was
re-run empirically (2026-09-10) and showed zero false positives. This is the concrete motivation
behind [[local_model_reliability_findings]] and behind chat being routed to Groq rather than
Ollama in this service (see below).

---

## RAG / vector store (`rag/RagRetrievalService.java`)

- Each resume is indexed **once** and reused across every future analysis against it — indexing
  is idempotent via `isIndexed()`, a `topK=1`, `similarityThresholdAll()` probe search scoped to
  that resume's chunks.
- `RESUME_ID_KEY = "resumeId"` metadata tag on every chunk; every search applies
  `filterExpression("resumeId == '<uuid>'")`. The class javadoc is explicit about why this
  matters: an unscoped search over the shared `vector_store` table would leak evidence chunks
  across candidates — one resume's content could surface as "evidence" for a different resume's
  analysis.
- `TokenTextSplitter` config: `chunkSize=40`, `minChunkSizeChars=20`, `minChunkLengthToEmbed=5`,
  `maxNumChunks=500`, `keepSeparator=true`.
- Backing store: `spring-ai-starter-vector-store-pgvector`, table `vector_store`,
  `dimensions=768` (matches `nomic-embed-text`'s output size), `index-type=hnsw`,
  `distance-type=cosine-distance`.

---

## Spring AI: hybrid Groq (chat) + Ollama (embeddings)

Both `spring-ai-starter-model-ollama` and `spring-ai-starter-model-openai` are on the classpath
at once — the pom's inline comments state the split directly: *"Ollama: used for local embeddings
only (nomic-embed-text) — chat is routed to Groq"* and *"OpenAI-compatible client, pointed at
Groq's endpoint for chat/tool-calling."* Groq has no dedicated Spring AI starter, so the
OpenAI-compatible client is repurposed by overriding `base-url`.

Two `application.yml` selector keys are what let both starters coexist without a duplicate-bean
conflict:

```yaml
spring.ai.model.chat: openai        # ChatModel bean backed by the OpenAI-compatible starter
spring.ai.model.embedding: ollama   # EmbeddingModel bean backed by the Ollama starter
```

```yaml
spring.ai.ollama.base-url: ${OLLAMA_BASE_URL:http://localhost:11434}
spring.ai.ollama.embedding.model: nomic-embed-text
spring.ai.ollama.init.pull-model-strategy: never   # don't auto-pull the model on startup

spring.ai.openai.base-url: https://api.groq.com/openai   # no trailing /v1 — client appends /v1/chat/completions itself
spring.ai.openai.api-key: ${GROQ_API_KEY}                # env var only, no default — startup fails without it
spring.ai.openai.chat.options.model: openai/gpt-oss-120b
spring.ai.openai.chat.options.temperature: 0.2

spring.ai.vectorstore.pgvector.initialize-schema: true
spring.ai.vectorstore.pgvector.dimensions: 768
spring.ai.vectorstore.pgvector.index-type: hnsw
spring.ai.vectorstore.pgvector.distance-type: cosine-distance
```

`GROQ_API_KEY` deliberately has no default (`${GROQ_API_KEY}`, not `${GROQ_API_KEY:default}`) —
unlike the DB credentials below, which do carry dev defaults. Secrets never get a literal
fallback in this system; local-only infrastructure credentials do.

---

## Security config

Same shape as auth-service's and jd-resume-service's `SecurityConfig`:

```java
.csrf(AbstractHttpConfigurer::disable)
.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
.exceptionHandling(handling -> handling.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
.authorizeHttpRequests(auth -> auth
        .requestMatchers("/health", "/error").permitAll()
        .anyRequest().authenticated())
.addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
```

`CompatibilityServiceApplication` uses `@SpringBootApplication(scanBasePackages = "com.callback")`
for the same reason as every other servlet consumer of common-security — `JwtAuthenticationFilter`
lives in `com.callback.security.jwt`, a sibling package to `com.callback.compatibility`, which the
default scan would miss.

No `@ControllerAdvice`/`GlobalExceptionHandler` exists here — every exception this service throws
carries its own `@ResponseStatus`, so Spring's default mapping suffices without a central advice
class.

| Exception | Status | Thrown when |
|---|---|---|
| `CompatibilityAnalysisNotFoundException` | 404 | `GET /compatibility/{id}` — missing OR owned by someone else |
| `UpstreamNotFoundException` | 404 | jd-resume-service returned 404 for the JD or resume fetch |
| `UpstreamUnauthorizedException` | 401 | jd-resume-service rejected the forwarded token |
| `UpstreamServiceException` | 502 | any other upstream error, or a network failure reaching jd-resume-service |

---

## `pom.xml` — dependencies

- `spring-ai-bom` (`spring-ai.version = 1.0.9`) imported in `dependencyManagement` — pins every
  Spring AI artifact version repo-wide-consistently for this module.
- `common-security` — shared JWT verification, same as every servlet service in this system.
- `spring-ai-starter-model-ollama` / `spring-ai-starter-model-openai` / `spring-ai-vector-store` /
  `spring-ai-starter-vector-store-pgvector` — see the hybrid-model section above.
- `spring-boot-starter-data-jpa` + `postgresql` (runtime) — persistence for
  `CompatibilityAnalysis`/`AnalysisSuggestion`, a separate JPA concern from the pgvector store
  even though both live in the same Postgres instance.
- No `WebClient` dependency anywhere — `RestClient` (blocking) is the only HTTP client type used,
  consistent with this being a fully synchronous/servlet service.

---

## `application.yml` — full key list

```yaml
spring:
  application:
    name: compatibility-service
  datasource:
    url: ${COMPATIBILITY_DB_URL:jdbc:postgresql://localhost:5433/callback_compatibility}
    username: ${DB_USERNAME:callback_admin}
    password: ${DB_PASSWORD:callback_password123}
  jpa:
    hibernate:
      ddl-auto: validate
    open-in-view: false
  flyway:
    baseline-on-migrate: true
    baseline-version: 1
  kafka:
    bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
  ai:
    model:
      chat: openai
      embedding: ollama
    ollama:
      base-url: ${OLLAMA_BASE_URL:http://localhost:11434}
      embedding:
        model: nomic-embed-text
      init:
        pull-model-strategy: never
    openai:
      base-url: https://api.groq.com/openai
      api-key: ${GROQ_API_KEY}
      chat:
        options:
          model: openai/gpt-oss-120b
          temperature: 0.2
    vectorstore:
      pgvector:
        initialize-schema: true
        dimensions: 768
        index-type: hnsw
        distance-type: cosine-distance
server:
  port: 8083
jd-resume-service:
  base-url: ${JD_RESUME_SERVICE_URL:http://localhost:8082}
compatibility:
  kafka:
    topic: analysis-requested
    group-id: compatibility-service
    listener:
      auto-startup: true
```

- **Variables (defaults are today's host values):** `COMPATIBILITY_DB_URL`, `KAFKA_BOOTSTRAP_SERVERS`,
  `OLLAMA_BASE_URL`, `JD_RESUME_SERVICE_URL`, `GROQ_API_KEY` (no default). Compose sets the first four
  to `postgres:5432`, `kafka:29092` (the in-network listener; `localhost:9092` is the host one),
  `http://ollama:11434` and `http://jd-resume-service:8082`.
- **Ollama runs in the compose stack by default.** The `ollama` service has no published port and a
  named volume `ollama-data`; `ollama-pull` is a one-shot that pulls `nomic-embed-text` and exits, and
  `compatibility-service` has `depends_on: ollama-pull: service_completed_successfully`, so it only
  starts once the model is there. Verified: a request from another container to
  `http://ollama:11434/api/embeddings` returned a 768-dimension vector, matching `dimensions: 768`.
  That Ollama is CPU-only. To use the host's Ollama (Metal), set
  `OLLAMA_BASE_URL=http://host.docker.internal:11434` in your local `.env` (kept out of `.env.example`);
  `ollama` and `ollama-pull` still start and pull in that case, because the dependency is unconditional.

- **Schema is managed by Flyway.** `db/migration/V1__baseline.sql` is a schema-only dump of the local
  `callback_compatibility` database; `ddl-auto` is `validate`. `baseline-on-migrate` with
  `baseline-version: 1` adopts a database Hibernate created earlier and runs V1 on an empty one. New
  changes go in `V2__*.sql`; V1 is never edited. **V1 leaves out `vector_store` and the `vector`,
  `hstore` and `uuid-ossp` extensions**: Spring AI's pgvector initializer creates the table, and a new
  compatibility database still needs those extensions created once by a superuser (compose does it in
  `docker/postgres-init.sql`, on the `pgvector/pgvector:pg16` image).

Note the datasource port is **5433**, distinct from every other service's `5432` — this service's
Postgres instance/schema (`callback_compatibility`) is fully separate infrastructure, not just a
separate database name on a shared instance.

---

## Tests — what's actually verified

No separate "verified manually" log exists for this service (unlike auth-service); the automated
test suite is the closest equivalent, and several tests hit real dependencies rather than mocks:

| Test class | What it proves | Real dependencies |
|---|---|---|
| `SpringAiSmokeTest` | Chat and embedding beans wire up and respond at all; embedding dimension matches config | Real Groq + real local Ollama |
| `MatchAssessmentTest` | Verdict boundaries (overall 49/50 and 74/75), the skills override at 39/40, halves rounding up, nulls | None |
| `CompatibilityControllerMatchTest` | `GET /compatibility/{id}` JSON has `overallScore` and `verdict` when completed, and both are null when pending, in progress or failed | Real controller and service; mocked repository, standalone MockMvc |
| `JdResumeServiceClientTest` | Bearer token forwarded verbatim on both text-fetch paths; upstream 401/404 map to the right local exceptions | `MockRestServiceServer` (no network) |
| `RagRetrievalTest` | Retrieval discriminates topically (a backend query doesn't surface an unrelated "barista" chunk and vice versa); `indexResumeIfAbsent` is a true no-op on re-index | Real pgvector + real Ollama embeddings |
| `SuggestionGuardTest` | What is dropped (years, sample bullets and first-person claims of unmentioned technology, including two seen live), what is kept, aliases, order | None |
| `CompatibilityScorerBatchTest` | Quote check, retry on missing/duplicate/invented numbers, failure after 4 attempts, one judgment and one scoring call for any number of requirements, schema and honesty rules in the prompt | Fake chat model |
| `AnalysisPipelineSuggestionTest` | The honesty check runs on the batched judgment's suggestions | Fake chat model |
| `CompatibilityEvalTest` (opt-in, `RUN_PROMPT_EVAL=true`) | Strong, average and low resumes get STRONG, AVERAGE and LOW; files go in `src/test/resources/eval/` | Real Groq, pgvector, Ollama |
| `CompatibilityScorerTest` | Well-covered JD produces in-range scores with non-blank suggestions; a genuine gap (e.g. Terraform/Ansible with zero evidence) reliably produces a suggestion naming that requirement; documents the llama3.2:3b → Groq precision improvement (see above) | Real Groq chat calls |
| `AnalysisRequestedListenerTest` (7 tests) | Real broker + database: a garbage record lands on `analysis-requested.DLT`; a listener whose `startIfRunnable` throws is attempted 3 times, runs no pipeline and leaves one dead letter (it uses `startIfRunnable` because the listener catches pipeline failures itself and marks `FAILED`, so those never reach the error handler) | Real Kafka + Postgres |
| `CompatibilityAnalysisServiceTest` | Full pipeline (jd-resume-service mocked, RAG + scorer real) surfaces a grounded suggestion for a genuine gap even against a short resume, where naive empty-evidence-as-signal would fail | jd-resume-service mocked via `@MockitoBean`; pgvector + Groq real |

## Build and run (host and Docker)

- **Packaging.** `compatibility-service` declares `spring-boot-maven-plugin`; its version
  (`${spring-boot.version}`) and the `repackage` execution come from the root `pom.xml`'s
  `pluginManagement` (the parent imports the Boot BOM, which carries no plugin versions or
  executions, so before that block the jar had no `Main-Class`). `mvn package` produces
  `target/compatibility-service.jar`, runnable with `java -jar`.
- **Docker.** `docker/java-service.Dockerfile` (`--build-arg SERVICE=compatibility-service`) builds and
  runs it as a non-root user; `docker compose up --build` starts it after postgres, kafka, redis and
  `ollama-pull`. Redis and Kafka are published on `127.0.0.1` only.
- **One config for both.** Hosts are `${VAR:default}` placeholders rather than Spring's relaxed binding,
  which drops dashes from env var names.

---

## Keeping this document current

When you change something structural — a new endpoint, a new reliability mechanism, a model
swap, a changed security rule — update the relevant section above in the same commit/PR. Treat
drift between this file and the code as a bug.
