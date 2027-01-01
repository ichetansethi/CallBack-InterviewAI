# voice-orchestrator — Architecture & Design Notes

This document explains what exists in `voice-orchestrator`, why each piece is built the way it
is, and the reasoning behind the non-obvious decisions. Update this file whenever the
architecture changes — a new endpoint, a new pipeline stage, a security fix — so it stays a
reliable map of the service instead of going stale.

## What this service is

A real-time voice interview pipeline. A client opens one WebSocket connection
(`/voice/session?token=<jwt>&questionSetId=<uuid>`), streams raw PCM audio chunks up, and this
service transcribes each utterance (local whisper.cpp), decides the interviewer's next move via an
LLM tool call (Groq, through Spring AI's OpenAI-compatible client) — grounded in a prepared
question list fetched once from question-service at connect time — synthesizes the response as
speech (local Piper), and streams the resulting audio back — sentence by sentence, so playback can
start before the whole response has finished synthesizing. Session/conversation state (the running
transcript, plus the question list and progress through it) lives in Redis for the life of the
connection plus a 48-hour TTL.

**This is not a proxy to OpenAI's realtime voice API.** Despite the pom comment and the
`spring-ai-starter-model-openai` dependency name, the "OpenAI-compatible client" here is pointed
at Groq and used purely for a text-only tool-call decision — the actual speech-to-text and
text-to-speech work is done by two unrelated local HTTP servers (whisper.cpp and Piper) that have
nothing to do with Spring AI.

Runs on port `8085`. Landed whole in a single commit (`79eff1a`, "Added Voice Orchestrator and
updated common security to accommodate ReactiveJwtAuthenticationFilter") that also introduced
`common-security`'s `ReactiveJwtAuthenticationFilter` and a new `docker-compose.yml` running
`redis:7-alpine` on port `6379` (since bound to `127.0.0.1` only; see "Build and run").

There is **no controller package, no `SecurityConfig`, and no REST endpoint** in this module —
the WebSocket handler is the only entry point.

## Why reactive/WebFlux, not servlet

Every other service in this system is `spring-boot-starter-web` (servlet/MVC). This one is
`spring-boot-starter-webflux`, because a voice pipeline needs to stream binary WebSocket frames
in both directions — receiving audio while simultaneously sending synthesized speech back — without
blocking a servlet thread per connection for the duration of an interview. This single choice is
what forced `common-security` to grow a second filter (`ReactiveJwtAuthenticationFilter`) — see
common-security/ARCHITECTURE.md for the full story of why a servlet `Filter` can't be reused here
(it can't even be loaded without `jakarta.servlet-api`, and its `ThreadLocal`-based
`SecurityContextHolder` is unsafe under WebFlux's non-blocking, thread-hopping execution model).

## Connection / auth flow

```
Client → WebSocket upgrade GET /voice/session?token=<JWT>&questionSetId=<uuid>
      │
      ▼
WebSocketConfig's SimpleUrlHandlerMapping (order=-1, so it's matched ahead of any future
@RestController mapping) routes to VoiceWebSocketHandler
      │
      ▼
VoiceWebSocketHandler.handle(session)
      1. token = query param "token"
         if missing or !jwtValidator.isValid(token) → session.close(POLICY_VIOLATION)
      2. questionSetId = query param "questionSetId", parsed as a UUID
         if missing or not a valid UUID → session.close(POLICY_VIOLATION)
      3. ownerEmail = jwtValidator.extractEmail(token)
      4. sessionId = ownerEmail + "::" + questionSetId   — see "Session identity" below, this
         replaced a client-supplied sessionId query param
      5. questionServiceClient.getQuestionSet(questionSetId, "Bearer " + token)
         — GET to question-service (see "Question-service integration" below); a 404 (question
           set doesn't exist OR isn't owned by this token — question-service deliberately returns
           the same 404 for both) → session.close(POLICY_VIOLATION); any other failure (401, 5xx,
           timeout, connection refused) → session.close(SERVER_ERROR), logged
      6. sessionRepository.loadOrCreate(sessionId, ownerEmail, fetchedQuestions)
         — Redis GET, or create+save with the fetched question list if absent. On a genuine resume
           (session already existed), the freshly-fetched question list is discarded in favor of
           what's already persisted — see InterviewSessionState's javadoc for why.
      7. send text ack frame: {"sessionId":"<id>"}
      8. session.receive().concatMap(handleIncomingAudioChunk) — per-connection audio pipeline begins
```

**This handler authenticates itself independently of `ReactiveJwtAuthenticationFilter`** — it
injects `JwtValidator` directly and never reads `ReactiveSecurityContextHolder`. See "Security
wiring" below for why the global filter still runs on every request (including this handshake)
but currently has no consumer in this service.

### Session identity — no longer a client-supplied id

Originally a client could pass `?sessionId=<uuid>` to resume a specific prior interview, or omit
it to get a freshly minted one. That's gone: **the resumable identity of an interview is now
`(ownerEmail, questionSetId)`**, computed server-side as `sessionId = ownerEmail + "::" +
questionSetId`. Reconnecting with the same token and the same `questionSetId` always lands on the
same Redis-stored session — there's no separate id for the client to track, store, or pass back.

This is deliberately different from a raw ownership check on a client-chosen id (the old
`state.ownerEmail().equals(ownerEmail)` comparison is gone because it's now structurally
impossible to violate): since the key itself embeds `ownerEmail`, a different user can never even
compute the same key, let alone collide with someone else's session, regardless of whether they
guess or observe a `questionSetId`. The actual authorization boundary is enforced by
question-service's own ownership check on every connect (step 5 above) — this service doesn't
independently re-verify anything beyond trusting that response, which is a deliberate delegation
of that check, not an oversight.

One consequence worth knowing: this ties one `questionSetId` to exactly one interview attempt per
candidate. There's no way to represent "retake this same question set" — that would need its own
distinct identifier (e.g. an attempt id), not implied by anything built here.

### Rejection close code: `POLICY_VIOLATION` (1008), not `NOT_ACCEPTABLE` (1003)

All four handshake-rejection paths above originally used `CloseStatus.NOT_ACCEPTABLE`, which maps
to WebSocket close code **1003**. Found wrong during live testing (see "Testing" below): RFC 6455
defines 1003 as *"received a type of data it cannot accept"* — the wire-level frame type (e.g.
binary vs. text), not a business-logic rejection like a bad JWT, a malformed UUID, or "you don't
own this resource." Spring's own `POLICY_VIOLATION` constant (code **1008**) is RFC 6455's actual
catch-all for *"received a message that violates its policy"* and is the correct fit here — fixed
to use that instead. (`CloseStatus.NOT_ACCEPTABLE`'s name is arguably a Spring naming footgun: it
evokes HTTP 406, a completely different axis — content negotiation, not auth/authorization — which
is likely what led to reaching for it originally.)

This still doesn't reject at the most standard layer: a real HTTP 401/403 during the Upgrade
request itself (before the WebSocket handshake completes) would be more universally actionable by
proxies, load balancers, and browser devtools than any WS close code, which requires the client to
inspect `close.code`/`close.reason` explicitly. Doing that in Spring WebFlux would mean rejecting
earlier — a `WebFilter`/handshake interceptor ahead of `VoiceWebSocketHandler` — rather than
accepting the upgrade and closing after the fact. Deliberately not done here; flagged as a possible
future improvement, not a bug.

### Message protocol
- **Inbound**: binary frames only, expected to be 16 kHz / 16-bit signed little-endian mono PCM.
  Any non-binary frame is silently ignored — *"anything else (e.g. a future text control message)
  is ignored for now."*
- **Outbound**: binary audio frames (one WAV per synthesized sentence, streamed as Piper returns
  them) and JSON text frames, each with a `type` (`ClientMessages`, added 2026-11-29 so the
  interview room can show captions, progress and a thinking state):
  - on connect: `session` (`sessionId`), then `progress` (`exchange`, `questionIndex` 0-based,
    `questionCount`, `followUps`, `lastReply` for a resumed room);
  - per turn: `state: thinking` when the utterance is flushed; `turn` (`heard`, `action`, `reply`
    and the progress the turn moves to) after the decision and before the audio; `state: listening`
    once the audio is sent and the turn saved, which is also the end-of-reply marker. An ending turn
    closes with 1000 instead of `listening`;
  - every transcript is first cleaned (`TranscriptCleaner`): bracketed and parenthesised
    non-speech tags are removed, whitespace is collapsed and trimmed. Brackets stuck to a word or
    holding fewer than two letters (`O(n)`, `(1)`) are kept; all-caps `[TAGS]` are always removed.
    The model, the `turn` frame, Redis and the Kafka event all get the cleaned text
  - no speech (nothing left after cleaning, e.g. only `[BLANK_AUDIO]` or `(music)`): `state: thinking` then `state: listening`, nothing else. No Groq
    call, nothing saved, turn count unchanged; logged as `voice_turn ... outcome=no_speech`. A tag
    next to real words is still speech;
  - on failure: `{"type":"error","message":"Sorry, something went wrong — could you repeat that?"}`.
    A `turn` frame followed by `error` was not committed.
  `heard` and `reply` are sent only to the candidate's own socket and are never logged.
  `VoiceWebSocketHandlerFramesTest` pins the order for success, failure before and after the
  decision, the ending turn and a resume. Full client-facing detail: `docs/API_CONTRACT.md` §9.

---

## Question-service integration

`QuestionServiceClient` (a small `WebClient` wrapper, same shape as `WhisperClient`/`PiperClient`)
calls question-service's `GET /questions/{id}` once per connection, during the handshake — see
"Connection / auth flow" above. This is what finally gives `TurnDecisionService`'s `"advance"`
action a real question to advance to; previously (see "Turn decision" below) there was no prepared
question list anywhere in this service, which was a likely reason the model never chose `advance`
in testing — it had nothing concrete to advance toward.

- **DTOs** (`QuestionSetDto`, `InterviewQuestionDto`) mirror question-service's own
  `QuestionSetResponse`/`InterviewQuestionResponse` field-for-field (`id`, `jdId`, `createdAt`,
  `questions[]` of `{category, questionText, rationale}`). Array order is the only ordering
  signal — question-service sorts server-side by its own `orderIndex` before responding, but
  doesn't expose that index in the response; this service just trusts array order.
- **Ownership is delegated, not re-checked here.** question-service's own `QuestionSetService`
  enforces that the question set belongs to the caller (matching the JWT subject), returning 404
  for both "doesn't exist" and "exists but isn't yours" — deliberately the same response for both,
  to avoid leaking which is which (same pattern as compatibility-service's own `findOwned`). Only
  that 404 is folded into `QuestionSetNotFoundException` here; a 401 (bad/expired forwarded token)
  is deliberately left as a distinct, generically-logged failure rather than being mislabeled as
  "not found" — collapsing them would hide a real auth-forwarding bug behind a misleading message.
- **Timeout**: 3s connect / 15s response, same reasoning and same mechanism
  (`ReactorClientHttpConnector` + `reactor.netty.http.client.HttpClient`) as
  `WhisperClientConfig`/`PiperClientConfig` — this call happens before anything else in the
  connection, so a hang here is worse than a hang mid-conversation: the candidate never even gets
  an ack.
- **Live-verified** (see "Testing" below) — real question sets fetched from a running
  question-service correctly drive `"advance"`/`"end"` decisions end-to-end.

### Two real bugs found and fixed by this live-testing pass

Neither was caught by compilation or unit tests; both were found the moment a real connection was
attempted.

1. **`pom.xml` had a stray full `compile`-scope dependency on `question-service`** (added in the
   same commit as this integration), even though this service only ever uses its own local
   `QuestionSetDto`/`InterviewQuestionDto`/`QuestionServiceClient` and never imports
   `com.callback.question.*`. Because `VoiceOrchestratorApplication` scans the widened
   `com.callback` base package (see "Security wiring" below), this pulled question-service's JPA
   entities and repositories onto voice-orchestrator's classpath and made Spring try to configure a
   SQL `DataSource` for a service that has none — `APPLICATION FAILED TO START` with "Failed to
   determine a suitable driver class" on every boot. Fixed by deleting the dependency entirely;
   the "no compile-time dependency between them" claim in "`pom.xml` — dependencies" above is now
   actually true again, not just documented as the intent.
2. **question-service's `GET /questions/{id}` 500'd on every call**, not just cross-owner ones:
   `QuestionSetController.get(@PathVariable UUID id)` never named its path variable, and this
   service's build has no `-parameters` compiler flag, so Spring couldn't resolve the binding
   (`IllegalArgumentException: Name for argument of type [java.util.UUID] not specified...`). Every
   other `@PathVariable` in this codebase (`JobDescriptionController`, `ResumeController`) names it
   explicitly (`@PathVariable("id")`); this one didn't. This is the exact call
   `QuestionServiceClient` makes on every voice-orchestrator handshake, so until it was fixed, no
   question-set-backed session could ever be created at all — not a cross-user edge case, a total
   block on this entire feature. Fixed by adding the explicit name in
   `question-service/.../QuestionSetController.java`.

---

## The per-utterance pipeline

Per WebSocket connection, two pieces of connection-scoped mutable state are constructed fresh
(neither is a Spring singleton): a `UtteranceBuffer` (wrapping the shared, stateless
`VoiceActivityDetector` bean) and an `AtomicReference<InterviewSessionState>` pointing at the
latest Redis-persisted state. All audio chunks for one connection are processed sequentially via
`concatMap`, so there's exactly one writer per session and no concurrent-write races within it —
no locking or multi-instance session-sharing logic exists or is needed under that assumption.

```
binary frame arrives
   │
   ▼
UtteranceBuffer.append(chunk)
   accumulates raw PCM bytes; computes chunkMs from byte length @ 16kHz/16-bit
   VoiceActivityDetector.isSilent(chunk) → tracks running speechMs / silenceMs
   returns true (flush) only once speechMs >= 300ms AND silenceMs >= 1500ms (SILENCE_HOLD_MS)
      (guards against flushing on leading silence before the candidate has said anything)
   │  (false → wait for more chunks)
   ▼ (true)
UtteranceBuffer.flushAsWav()
   WavEncoder.encode(pcmBytes, 16000, 1, 16) — hand-rolled 44-byte RIFF/WAVE/fmt/data header,
   no external audio library needed. Resets buffer state for the next utterance.
   │
   ▼
WhisperClient.transcribe(wavBytes)
   multipart POST {whisper.base-url}/inference (whisper.cpp server mode), field "file",
   filename "utterance.wav", content-type audio/wav; field "prompt" = the whisper.prompt glossary
   → WhisperTranscriptionResponse{text} — mirrors whisper.cpp's {"text": "..."} response shape
   │
   ▼
processTurn(session, transcript, stateRef)
   ├─▶ TurnDecisionService.decideNextTurn(transcript, currentState) → TurnDecision{action, responseText}
   │        (Groq tool call — see "Turn decision" below)
   ├─▶ TextToSpeechStreamer.speak(session, decision.responseText())
   │        splits into sentences, synthesizes + streams each in order (see "TTS streaming" below)
   ├─▶ ONLY after speech has been fully handed to the WebSocket:
   │      sessionRepository.save(current.withTurn(new TurnRecord(transcript, action, responseText)))
   │      stateRef.set(saved)
   └─▶ if action == "end": session.close(CloseStatus.NORMAL) — see "Reaching a clean end state" below
```

### Why the save happens after the speech is sent, not before

Explicit comment in `processTurn`: *"Commit only after the response has actually been synthesized
and sent — not before attempting delivery. That way a failure partway through (e.g. Piper is
down) leaves the session at its prior turn instead of silently advancing past a question the
candidate never heard."* This is not a delivery guarantee — there's no client-side ack, so it
can't confirm the candidate actually *heard* the audio, only that this service successfully
handed it to the WebSocket transport. The comment is explicit that closing that gap is "real added
complexity... deliberately not built here."

### Failure isolation per utterance

The whole whisper → decide → speak → save chain is wrapped in `.onErrorResume` per utterance. On
any failure: log, send the fallback error text frame; if *that* send also fails, log and swallow
rather than propagate — one bad utterance never tears down the whole connection. Because the save
step never ran, the candidate's next utterance is effectively answering the same question again
(turn state wasn't advanced), which is the intended recovery behavior given the "commit after
delivery" rule above.

---

## Audio processing details

### `VoiceActivityDetector`
Energy-based VAD: RMS amplitude of signed 16-bit LE PCM samples, `SILENCE_RMS_THRESHOLD = 500`.
Explicitly documented as *"the simplest viable version — a proper ML VAD model is a later upgrade,
not a blocker for a working pipeline."*

### `UtteranceBuffer`
Only `LEAD_IN_MS = 500` of audio from before speech starts is kept, so a long pause does not grow
the buffer or reach Whisper as silence. A blip shorter than the 300 ms minimum that is followed by
the full silence hold is dropped the same way. Speech, and the pauses inside it, are kept whole.

`MIN_SPEECH_MS_BEFORE_FLUSH = 300`, `SILENCE_HOLD_MS = 1500` — an utterance only flushes once it
has accumulated real speech and then held silence for a sustained period, avoiding both
premature flushing on brief pauses and flushing on pure background silence.

**`SILENCE_HOLD_MS` was originally 700ms; live end-to-end testing found this too short.** A
candidate pausing ~1.2s mid-sentence to think (a normal pause, not a stopping point) was flushed
as end-of-utterance: the pipeline transcribed the fragment before the pause, the interviewer
generated and spoke a response to that half-formed sentence, and the rest of the candidate's
answer became a second, disconnected turn. Confirmed via `redis-cli` on the session state:
`turnCount` incremented twice for what was semantically one answer, with two fragmentary
transcripts instead of one coherent one. Raised to 1500ms, which comfortably exceeds a natural
thinking pause; a regression test
(`UtteranceBufferTest.doesNotFlagEndOfUtteranceOnAMidThoughtPauseUnderTheHoldThreshold`) pins this.
**Trade-off, stated plainly**: this adds up to ~800ms of latency to every genuine end-of-turn
detection — see "Real end-to-end latency" below, where median measured latency was already ~1.9s
before this change, so the true end-to-end number is now higher. A fixed energy-based silence
threshold fundamentally can't distinguish "still thinking" from "done talking" — raising the
number trades false positives (premature cutoffs) for slower turn-taking, it doesn't eliminate the
underlying ambiguity. A semantic/ML VAD (or a pause-fillers-aware heuristic) is the real fix, not
attempted here.

### `WavEncoder`
Prepends a standard 44-byte PCM WAV header (RIFF/WAVE/fmt /data chunks) to raw PCM bytes — no
external audio library dependency for this. Every header field (RIFF size, format markers,
channel count, sample rate, bits-per-sample, data size) is unit-tested byte-for-byte.

---

## Turn decision (`turn` package) — strict JSON output from Groq, not a realtime voice API

`TurnDecisionService`:

```java
public TurnDecisionService(ChatClient.Builder chatClientBuilder) {
    this.chatClient = chatClientBuilder.build();
}
```

- `decideNextTurn(transcript, state)` wraps a **blocking** `ChatClient.call()` exchange in
  `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())` — explicit comment: *"this
  class is used from voice-orchestrator's reactive WebSocket pipeline and must never block a
  Netty event loop thread."* This is the one place a blocking Spring AI call is deliberately
  shifted off the reactive thread pool.
- **`MAX_ATTEMPTS = 4`**, rate-limit-aware backoff between attempts (`backoffBeforeRetry`): ~12s if
  the failure message contains `"429"`/`"rate_limit"`, ~300ms otherwise. Originally a flat 300ms
  regardless of failure type — a gap relative to `CompatibilityScorer.backoffBeforeRetry` in
  compatibility-service, which already had this distinction (see
  [[local_model_reliability_findings]]: *"Rate limits interact badly with retry-without-backoff...
  immediately retrying a 429 just re-hits the same limit"*). Brought into parity so a burst of
  Groq free-tier rate limiting doesn't burn through all 4 attempts in under a second.
- **`MODEL_CALL_TIMEOUT = Duration.ofSeconds(30)`**, enforced via a dedicated cached daemon-thread
  executor (`"turn-decision-model-call"`) and `Future.get(timeout)`. The class's own comment
  cross-references `CompatibilityScorer.MODEL_CALL_TIMEOUT` in compatibility-service directly —
  this guards against the same failure mode: a runaway tool-call repetition loop hanging the
  exchange indefinitely, which Spring AI's own tool-execution loop has no built-in cap against.
- **Strict JSON-schema output, not a tool call**: the request sets `response_format` to a strict
  JSON schema (`TurnDecisionService.responseFormat`) with `action` and `responseText`, and the
  reply's content is parsed as a `TurnDecision`. The schema's `action` enum is this turn's
  `TurnActionPolicy.allowedActions`, so Groq can't return a disallowed action. This replaced the
  earlier `submitTurnDecision` tool (`TurnDecisionRecorder`, deleted): a tool call made Spring AI
  send the tool result back for a second, wasted completion, so each turn cost two requests instead
  of one. compatibility-service and question-service still use single-tool exchanges — see
  [[local_model_reliability_findings]]. The call timeout (`ModelCallTimeout`) and 429 handling come
  from the shared `common-ai` module.
- Failure modes that trigger a retry: the model returns no content or content that isn't valid
  JSON for a `TurnDecision`, returns a blank `responseText`, or returns an `action` outside `{follow_up, advance, end}` (case-insensitive) —
  this last check was added alongside the question-service integration below, since `action` now
  drives real business logic (advancing `currentQuestionIndex`), not just prose the model happens
  to produce. After `MAX_ATTEMPTS` is exhausted: `IllegalStateException("Model failed to produce a
  valid turn decision after 4 attempts", lastFailure)`, which propagates up through the reactive
  chain and is caught by `VoiceWebSocketHandler`'s `.onErrorResume` (the fallback error-message
  path).

### Question-set-aware prompting

`buildTurnPrompt` now includes, in addition to the exchange number (see "Reaching a clean end
state" below): the current prepared question's category and text, and — if there is one — the
*next* prepared question's category and text, or an explicit "this is the last prepared question,
end instead of advancing" instruction if there isn't. This directly addresses a finding from live
testing: `"advance"` previously had no concrete question to advance to anywhere in the prompt, and
the model was observed to never choose it. Giving it a real next question, and explicitly telling
it when there's nothing left, fixes that — **re-verified live** (see "Testing" below): across a
7-question set, the model chose `"advance"` repeatedly, each time asking exactly the next prepared
question's text, and correctly chose `"end"` (not another `"advance"`) once positioned on the last
prepared question.

`InterviewSessionState.withTurn` clamps `currentQuestionIndex` at the last valid index regardless
of what the model returns, as a deterministic safety net — if the model says `"advance"` while
already on the last question despite being told not to, the index simply doesn't move past the end
(and the exchange-count cap still applies as a second, independent path to `"end"`). This is a
different mechanism from the exchange-count guidance: running out of prepared questions is an
objective fact this service can enforce in code, not something worth leaving purely to the model's
judgment.
- `TurnDecision{action, responseText}` — `action` is one of `"follow_up"`, `"advance"`, or `"end"`
  per the tool parameter's description; this is validated only by the prompt instruction, not
  enforced in code as an enum.
- The prompt renders the full turn history (`state.history()`) as alternating `"Candidate: ..."` /
  `"Interviewer: ..."` lines, plus the latest transcript, as the user message — so every decision
  is made with the full conversation-so-far in context, not just the latest utterance.

## Reaching a clean end state

Originally there was no way for an interview to end on its own: `action` only ever meant
`"follow_up"` or `"advance"`, no question-set concept existed anywhere in this service (no call to
question-service), and no code path ever closed the connection based on interview progress — it
just stayed open until the client disconnected or an unhandled error occurred. Confirmed as a real
gap via live testing, not assumed.

Fixed by adding a third action, `"end"`: the system prompt instructs the model to end the
interview with a closing remark once it's covered enough ground. `VoiceWebSocketHandler.processTurn`
speaks that closing remark and saves the final turn exactly as any other turn, then — only after
both have succeeded — `closeIfInterviewEnded` calls `session.close(CloseStatus.NORMAL)`. Closing
after speech has been sent (not before) keeps the same "commit after delivery" discipline the rest
of `processTurn` already follows.

**Verified live** (three separate sessions): the model only chose `"end"` when the candidate gave
an explicit verbal cue ("I don't have anything else to add" / "that's everything from my side") —
never spontaneously from context alone in an initial test. Each time, the WebSocket closed with
code **1000 (normal closure)**, confirmed by forcing a subsequent send into the closed socket and
observing `ConnectionClosedOK: received 1000 (OK)` client-side.

### Why it didn't end on its own at first, and the fix for that

The original prompt told the model "roughly 5-8 substantive exchanges is typically enough" in
prose, but never told it the actual exchange number — `buildTurnPrompt` only rendered the
conversation as unstructured `"Candidate: ... \nInterviewer: ..."` text. For the model to know it
was on exchange 8, it would have had to accurately count conversational pairs embedded in that
prose itself, which is unreliable for a model tuned for fast, low-temperature tool-calling. Across
8 organic turns in testing, it never did — every decision was `"follow_up"` until an explicit
candidate cue forced `"end"`.

Fixed by making the exchange number an explicit fact instead of something to infer:
`TurnDecisionService.buildTurnPrompt` now computes `currentExchangeNumber = state.turnCount() + 1`
and puts it as the first line of the user message (`CURRENT EXCHANGE NUMBER: %d`). The system
prompt references two named constants instead of vague prose: `MIN_EXCHANGES_BEFORE_END = 6` (the
model is told never to end before this exchange, no matter how confident it feels) and
`TARGET_MAX_EXCHANGES = 8` (the model is told to end by this exchange regardless). Between 6 and
8, it's told to end as soon as it has a well-rounded picture rather than continuing to probe. This
is still prompt-level guidance, not a hard enforcement in code — nothing forces `action = "end"` at
exchange 8 if the model disregards the instruction, so a runaway interview that ignores the prompt
is still theoretically possible. **Re-verified live** (see "Testing" below): with no explicit
candidate cue at all, the model chose `"end"` unprompted exactly at exchange 6
(`MIN_EXCHANGES_BEFORE_END`), with `currentQuestionIndex` still only at 3 of 6 — confirming the
exchange-count path really is independent of, and can preempt, the question-list-exhaustion path.

**Deliberately not built**: a hard code-level cap (e.g. force `action = "end"` once
`state.turnCount()` reaches some ceiling regardless of what the model returns) would make this
fully bulletproof, but that's a separate, more invasive change — not implied by "tell the model the
turn count," and not added without a deliberate decision to trade model judgment for a hard
guarantee.

**What this deliberately doesn't do**: there is still no question-set exhaustion concept — this
service has no integration with question-service and doesn't track a target number of questions.
The model decides when to end purely from the conversation so far, the same way it already decides
`"advance"` without any actual prepared question list. If a hard question-count cap or
question-service integration is wanted later, that's a separate, larger feature, not implied by
this fix.

### Current ending model (2026-09-30): questions end it, follow-ups are capped, exchanges are a safety net

Superseding the exchange-count prompt rules above for sessions with prepared questions. All three
limits live in `TurnActionPolicy.allowedActions(state)`, a pure function that `TurnDecisionService`
both renders into the prompt (`ALLOWED ACTIONS THIS TURN: ...`) and enforces: a tool call choosing
anything else is rejected and the model gets another attempt within the turn budget. Rejecting,
not rewriting, is deliberate — `responseText` was written for the action the model chose.

| Situation | Allowed |
|---|---|
| Opening exchange | `advance` (asks Q1) |
| Mid-question, < 2 follow-ups | `follow_up`, `advance`, `end` |
| Mid-question, 2 follow-ups (`MAX_FOLLOW_UPS_PER_QUESTION`) | `advance`, `end` |
| Last question | `end` — no `follow_up`, never `advance` |
| Exchange ≥ safety cap | `end` |

- `followUpCountForCurrentQuestion` lives in `InterviewSessionState` (Redis) next to
  `currentQuestionIndex`; `withTurn` resets it whenever the cursor moves (and on the opener).
- The ending is deterministic: the exchange that answers the last question can only be `end`, so
  the last question gets no follow-up, however thin the answer.
- The safety cap is `1 + questions × (2 + 1)` — 22 for 7 questions. The other rules now allow at
  most `3 × questions − 1` exchanges (20 for 7), so it only fires if they were bypassed.
- The model ends on the last answer, or earlier only if the candidate asks to stop. The "never end before exchange 6 / by exchange 8" rules are gone for
  question-backed sessions; sessions with **no** prepared questions keep judgment-based ending with
  a fixed cap of 8 (`NO_QUESTIONS_MAX_EXCHANGES`), since they have nothing else to end on.
- The old "last question → end instead" rule was prompt-only plus the index clamp (an `"advance"`
  there was accepted and clamped); it is now enforced like the others.

---

## TTS streaming (`tts` package)

- **`SentenceSplitter`** — splits a complete string into sentences via a lookbehind regex on
  terminal punctuation (`.?!`). This is the path actually used today, since `TurnDecisionService`
  returns one complete `responseText` string, not a token stream.
- **`TextToSpeechStreamer.speak(session, text)`** — splits into sentences, then
  `.concatMap(sentence -> piperClient.synthesize(sentence).flatMap(bytes -> session.send(...)))`.
  Deliberately `concatMap`, not `flatMap` — the class javadoc is explicit: sentences must reach
  the client **in order** (`flatMap` gives no ordering guarantee across concurrently-synthesizing
  sentences of different latency), and `WebSocketSession.send()` must never be invoked
  concurrently with itself on the same session. This is the mechanism that lets sentence 1's audio
  start playing while sentence 2 is still being synthesized, rather than waiting for the entire
  response before speaking anything.
- **`SentenceBoundaryBuffer`** and **`TextToSpeechStreamer.speakStream()`** — built but currently
  **unused**. `SentenceBoundaryBuffer` buffers a `Flux<String>` of token-by-token text deltas into
  complete sentences (flushing any trailing partial sentence when the source completes), which
  would let the pipeline start synthesizing speech before the LLM has finished generating its full
  response. This is forward-looking infrastructure for if/when `TurnDecisionService` streams its
  output token-by-token instead of returning a single blocking string — not dead code to remove,
  but not on the active code path today.

---

## HTTP clients to Whisper and Piper — buffer size and timeouts

`WhisperClientConfig`/`PiperClientConfig` each build their `WebClient` with explicit
`ReactorClientHttpConnector`-backed settings, not WebFlux's defaults. Both gaps below were found
via live end-to-end testing against real local whisper.cpp/Piper servers, not by inspection.

- **Response buffer size (`PiperClientConfig` only)**: WebFlux's default in-memory buffer cap for
  a fully-buffered response body (`bodyToMono(byte[].class)`, as `PiperClient.synthesize` uses) is
  256KB. A single synthesized sentence's raw audio can exceed that — hit in testing as
  `DataBufferLimitException: Exceeded limit on max bytes to buffer : 262144`, which `processTurn`'s
  `onErrorResume` treated identically to Piper being down (fallback message, turn not committed) —
  except Piper was actually healthy the whole time. Raised to 10MB via
  `ExchangeStrategies.builder().codecs(...).maxInMemorySize(...)`, comfortably past any realistic
  one-sentence clip.
- **Response/connect timeouts (both clients)**: neither `WebClient` had any timeout configured
  before. A backend that's fully down (nothing listening on the port) fails the connection
  quickly — confirmed for both whisper.cpp-down and Piper-down, fallback message delivered in
  roughly 1-2s. But a backend that's *alive and unresponsive* (process hung, not crashed) had no
  timeout guard at all and could have stalled a turn indefinitely with no fallback ever firing —
  the same class of failure as `TurnDecisionService.MODEL_CALL_TIMEOUT` guards against for the
  Groq call, just previously unguarded on this side of the pipeline. Both clients now set a 3s
  connect timeout and a 15s response timeout via a `reactor.netty.http.client.HttpClient`, generous
  headroom over real local inference/synthesis time for one utterance or one sentence.

---

## Redis: session/conversation state store (not pub/sub, not a cache)

`RedisConfig` defines exactly one bean — a `ReactiveRedisTemplate<String, InterviewSessionState>`
with a plain `StringRedisSerializer` for keys and a `Jackson2JsonRedisSerializer` (reusing the
app's own auto-configured `ObjectMapper`) for values.

`InterviewSessionRepository`:
- Key format: `"voice:session:" + sessionId`, where `sessionId` is now `ownerEmail + "::" +
  questionSetId` (see "Session identity" above) — no longer a client-supplied or randomly
  generated UUID.
- `TTL = Duration.ofHours(48)`, **refreshed on every save** (a sliding TTL, not fixed-from-creation)
  — comment: *"How long an abandoned session stays resumable in Redis; refreshed on every save, so an
  active interview never expires mid-conversation."*
- `loadOrCreate(sessionId, ownerEmail, questions)` — `GET`, and if empty, creates and saves a
  fresh `InterviewSessionState.newSession(...)` seeded with the question list fetched from
  question-service for this connection. If a session already exists, the passed-in `questions` are
  discarded — the persisted list wins, so an interview's questions can't silently change mid-way
  even if question-service's own data changes later.

Redis here **is** the store of the interview transcript for the life of the connection (and up to
48 hours after) — not a cache in front of some other database. `InterviewSessionState.history` is
a `List<TurnRecord>`; `TurnRecord{transcript, action, responseText}` is one full turn: what the
candidate said, what the interviewer decided to do, and what it said back.
`InterviewSessionState.questions` is the prepared question list (fetched once, at creation, from
question-service) and `currentQuestionIndex` is this service's own progress cursor into it —
question-service itself has no "current question" concept, only a flat ordered list.
`InterviewSessionState.withTurn(...)` returns a new immutable state (copy-on-write of the history
list) with an incremented `turnCount`, `currentQuestionIndex` advanced (and clamped) if the turn's
action was `"advance"`, and bumped `updatedAt` — no in-place mutation of persisted state.

### Hand-off to session-history-service (`session-completed` Kafka topic)

A finished interview is published to Kafka for session-history-service to store and generate
feedback on. **Only an `"end"` decision publishes** — `closeIfInterviewEnded`, after the closing
remark has been spoken and the final turn saved, and before the WebSocket is closed. Any other
disconnect (network drop, client close, error) publishes nothing: the session stays resumable in
Redis until the TTL, and `doFinally` only logs that the connection ended.

`SessionCompletedPublisher.publishCompleted(state, questionSetId)`:
- maps the state with `SessionCompletedEventMapper` — each `TurnRecord` becomes a `CANDIDATE`
  turn then a `COACH` turn (`turnIndex` 0..2n-1). The coach turn's `questionRationale` is recovered
  by replaying `InterviewSessionState.nextQuestionIndex` (the same rule `withTurn` uses) over the
  history; a closing `"end"` reply carries none. `startedAt`/`endedAt` are the state's
  `createdAt`/`updatedAt`.
- gives each completed interview a **fresh random UUID** as its `sessionId`. The Redis identity
  (`ownerEmail::questionSetId`) recurs every time the same candidate practises the same question
  set, and session-history-service is idempotent on `sessionId` — a derived id would make it
  silently drop every later run.
- sends off the Netty event loop (`boundedElastic` — `KafkaTemplate.send` can block on a metadata
  fetch), keyed by that UUID, with no `__TypeId__` header and ISO-8601 timestamps (Boot's
  `ObjectMapper`). Producer timeouts are bounded (`max.block.ms` 5s, `delivery.timeout.ms` 15s) so
  a broker outage surfaces in seconds, not Kafka's 60s default.
- **deletes the Redis session only after the broker acks**, so reconnecting starts a fresh
  interview instead of appending to a finished one. If publishing fails, the handler logs it,
  closes the connection normally anyway, and the transcript stays in Redis until the TTL.

The wire contract (`DTO/SessionCompletedEvent`, `DTO/TranscriptTurnDto`) is a local copy of
session-history-service's consumer DTOs, not a shared dependency — keep field names in step by hand.
Both services declare the topic (1 partition, 1 replica) because the broker has auto-create off;
`spring.kafka.admin.operation-timeout: 5s` stops that declaration from delaying startup by 30s when
Kafka is down.

**Not published**: abandoned interviews (never reach `"end"`) — they expire from Redis 48 hours after the
last save without a history record, so session-history-service's `ABANDONED` status is never produced yet.

**Feedback can be lost when Groq is down for more than about a minute** (seen 2026-11-29 with the
daily quota exhausted): session-history-service stores the session and transcript, then retries
feedback generation 5 times over ~62s (`KafkaConsumerConfig`); after that the event is skipped and
the session stays without feedback, with nothing to generate it later.

**Double feedback in scripted runs was the script, not the service** (found 2026-11-29): the
`llm_usage` lines showed two `generate-feedback` calls per scripted interview, after an HHH000437
save failure and a Kafka redelivery. `voice_interview_run.py` deleted the session rows while
session-history was still waiting on Groq, so the feedback save pointed at a deleted session; the
redelivery re-created the session after cleanup (5 such leftovers were found, two from the
2026-10-20 runs). The script now waits for the feedback before cleaning up and checks there is
exactly one summary. `SessionCompletedSingleFeedbackTest` (session-history-service) covers one model
call per event, a real recorded event, and the delete-mid-generation failure itself.

---

## Security wiring — the whole `ReactiveJwtAuthenticationFilter` story, from this service's side

This is the most structurally distinctive fact about this module relative to every servlet
sibling service, and relative to the auth-service template this documentation style is based on:
**there is no `SecurityConfig`, no `@EnableWebFluxSecurity`, and no `SecurityWebFilterChain` bean
anywhere in this module — and none is needed.**

`common-security`'s `ReactiveJwtAuthenticationFilter implements WebFilter`. Spring Boot's reactive
web autoconfiguration collects every `WebFilter` bean in the application context and splices it
into the request-handling pipeline automatically, regardless of whether Spring Security's own
filter-chain machinery is present. Since `VoiceOrchestratorApplication` uses the same
`@SpringBootApplication(scanBasePackages = "com.callback")` widened scan every sibling service
uses (with a comment explaining that `JwtAuthenticationFilter` and `ReactiveJwtAuthenticationFilter`
are each conditionally guarded so only the one matching this app's actual reactive stack is ever
instantiated — see common-security/ARCHITECTURE.md), `ReactiveJwtAuthenticationFilter` is
auto-detected and runs on every request this service handles, including the WebSocket handshake
GET to `/voice/session` — with **zero explicit wiring required**.

### But the filter has no consumer here today

`VoiceWebSocketHandler` never reads `ReactiveSecurityContextHolder.getContext()`. Instead, it
performs its own independent `jwtValidator.isValid(token)` / `extractEmail(token)` calls directly
against the `token` query parameter (see "Connection / auth flow" above). Combined with the
filter's own unconditional pass-through behavior when no valid token is present (*"let it through
unauthenticated; reject downstream if needed"* — see common-security/ARCHITECTURE.md), this means:
**the global filter genuinely runs on every request but currently has no functional effect in
this service.** It populates the Reactor-context-scoped security identity; nothing downstream
reads it. This is intentional-but-currently-redundant plumbing, not a bug — it exists so that any
future plain reactive REST endpoint this service might grow gets request authentication "for
free," matching common-security's design goal used by every other consumer. Doing the WebSocket
handshake's own auth check by hand, independent of the filter, sidesteps a genuinely awkward
corner of Spring WebFlux: a `WebSocketHandler.handle()` method doesn't naturally inherit the
Reactor context the way a controller method invoked mid-`WebFilter`-chain does, so wiring the two
together cleanly is nontrivial — the handler doing its own check is the pragmatic choice given
that, not an oversight.

**The actual authorization-relevant checks for this service's one real endpoint are entirely
in `VoiceWebSocketHandler`**: token validity, and (since the session-identity change in "Session
identity" above) trusting question-service's own per-`questionSetId` ownership check on every
connect — there's no separate in-Redis ownership comparison anymore, because the
`ownerEmail + "::" + questionSetId` key makes a cross-owner collision structurally impossible
rather than something to check for after the fact.

---

## `pom.xml` — dependencies

- `common-security` — pulls in `JwtValidator`, `RsaPublicKeyLoader`, and (crucially, this being
  the one WebFlux consumer) `ReactiveJwtAuthenticationFilter`. The inert `JwtAuthenticationFilter`
  (servlet) also ships transitively but is guarded off by `@ConditionalOnClass(Filter.class)` —
  it never loads, since `jakarta.servlet-api` isn't on this service's runtime classpath.
- `spring-boot-starter-webflux` — the whole app's reactive foundation.
- `spring-boot-starter-data-redis-reactive` — the reactive Lettuce client backing
  `ReactiveRedisTemplate`.
- `spring-ai-starter-model-openai` — pom comment: *"OpenAI-compatible client, pointed at Groq's
  endpoint for chat/tool-calling"* — the same trick compatibility-service and question-service use
  to talk to Groq (which has no dedicated Spring AI starter of its own).
- `spring-kafka` — `KafkaTemplate` for publishing `session-completed` (see "Hand-off to
  session-history-service"). Producer only; this service consumes nothing.
- `reactor-test` (test scope) — backs the `StepVerifier`-based tests for `SentenceBoundaryBuffer`.
- **No `spring-boot-starter-security` and no `spring-security-config`/`spring-security-webflux`
  starter anywhere on this module's own dependency graph.** Every Spring Security primitive it
  uses (`UsernamePasswordAuthenticationToken`, `ReactiveSecurityContextHolder`, `WebFilter`)
  arrives transitively through `common-security`'s own (non-`provided`) `spring-security-web`
  dependency — this service never chose a security starter itself.
- **No new dependency was needed for `QuestionServiceClient`.** It's a plain `WebClient` built the
  same way `WhisperClient`/`PiperClient` are, using `reactor-netty-http` (for the connect/response
  timeout wiring) that already arrives transitively via `spring-boot-starter-webflux`. voice-
  orchestrator and question-service are separate deployable services communicating over HTTP —
  there is no compile-time dependency between them, and `QuestionSetNotFoundException` here is
  this service's own local class, not question-service's internal one of the same idea.

---

## `application.yml` — every key

```yaml
spring:
  application:
    name: voice-orchestrator
  data:
    redis:
      host: ${REDIS_HOST:localhost}
      port: ${REDIS_PORT:6379}
  kafka:
    bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
    admin:
      operation-timeout: 5s
      close-timeout: 2s
  ai:
    openai:
      base-url: https://api.groq.com/openai
      api-key: ${GROQ_API_KEY}
      chat:
        options:
          model: openai/gpt-oss-120b
          temperature: 0.2
server:
  port: 8085
whisper:
  base-url: ${WHISPER_BASE_URL:http://localhost:8090}
  prompt: ""   # off by default
piper:
  base-url: ${PIPER_BASE_URL:http://localhost:8091}
services:
  question-service:
    base-url: ${QUESTION_SERVICE_URL:http://localhost:8084}
session-history:
  kafka:
    topic: session-completed
turn-decision:
  max-turn-duration: 20s
```

- `spring.data.redis.host`/`port` — targets the `redis:7-alpine` container added by
  `docker-compose.yml` in the same commit (compose service `redis`, port-mapped
  `127.0.0.1:6379:6379`; `REDIS_HOST` / `REDIS_PORT` override it, and compose sets `REDIS_HOST=redis`).
  No password configured — an unauthenticated Redis, which is why the host port is bound to loopback
  only: acceptable for local dev, not for a LAN.
- `spring.ai.openai.*` — same Groq-via-OpenAI-compatible-client pattern as every other Groq-backed
  service here: `api-key` from `${GROQ_API_KEY}` only (no literal fallback), model
  `openai/gpt-oss-120b`, low temperature (`0.2`) appropriate for a structured tool-call decision
  rather than creative text.
- `whisper.prompt` — optional initial prompt sent with every `/inference` request (the pinned
  server, `642b5d32`, reads the `prompt` field). **Empty by default.** Tried on 2027-01-01 with a
  glossary of technical terms: spelling improved ("idempotent", "javax"), but non-speech clips came
  back as invented text (`www.mooji.org` for a low thump), which passes the no-speech check and
  starts a turn. Test noise clips before turning it on.
- `whisper.base-url` / `piper.base-url` — plain custom properties, injected via `@Value` into
  `WhisperClientConfig`/`PiperClientConfig`'s respective `WebClient` beans. These point at local
  server-mode instances of whisper.cpp and Piper — infrastructure entirely outside Spring AI's
  model abstractions. Overridable with `WHISPER_BASE_URL` / `PIPER_BASE_URL`, defaulting to the
  local ports; in compose they default to `http://whisper:8090` / `http://piper:8091`. Run whisper.cpp on the host rather than in Docker: Docker Desktop's Linux VM has no
  Metal, so a container is CPU-only — measured 2026-10-17 on jfk.wav (base.en, `/inference`):
  ~85-120ms on the host (Metal) vs ~810-980ms in a CPU-only container.
- `services.question-service.base-url` — same `@Value`-into-`WebClient` pattern, injected into
  `QuestionServiceClient`. It is `${QUESTION_SERVICE_URL:http://localhost:8084}`, the same variable
  name the gateway and the other services use for question-service.
- `spring.kafka.bootstrap-servers` — `${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}`: docker-compose's `kafka` host listener by default,
  and compose sets `kafka:29092`, the in-network listener (`localhost:9092` inside a container is the container itself).
  `spring.kafka.admin.*` bounds startup-time topic creation (see "Hand-off to
  session-history-service"). `session-history.kafka.topic` is the topic name, shared by the
  `NewTopic` bean and `SessionCompletedPublisher`.
- No `spring.data.redis.password`, no Redis SSL/timeout tuning, no actuator/management
  configuration — deliberately minimal, dev-focused config.

---

## Testing — what's verified, and the real gap

Mostly pure-logic, dependency-free classes are unit tested. The one integration-level exception is
the Kafka hand-off (`SessionCompletedPublisher*Test`), which runs `@SpringBootTest` against the real
local broker and Redis — so those two must be running. There is still no WireMock stand-in for
Whisper/Piper/Groq and no reactive WebSocket integration test of `VoiceWebSocketHandler` itself.

| Test class | Coverage |
|---|---|
| `UtteranceBufferTest` | Silence-only audio never flags end-of-utterance; sufficient speech + silence does; `flushAsWav` produces a valid WAV header and resets buffer state so a post-flush append doesn't immediately re-trigger |
| `VoiceActivityDetectorTest` | Zero-sample and empty-buffer chunks are silent; a strongly alternating chunk is not; boundary behavior around the RMS threshold |
| `WavEncoderTest` | Every header field verified byte-for-byte; PCM payload appended unchanged after the header |
| `SentenceBoundaryBufferTest` | Streaming deltas emit a sentence exactly on terminal punctuation; a never-terminated trailing fragment flushes on source completion; empty source produces nothing |
| `SentenceSplitterTest` | Splits on terminal punctuation; punctuation-less input stays one "sentence"; blank input → empty list |
| `InterviewSessionStateTest` | `"advance"` moves `currentQuestionIndex` forward; `"follow_up"` leaves it unchanged; repeated `"advance"` past the last question clamps rather than going out of bounds; an empty question list leaves the index at 0 |
| `SessionCompletedEventMapperTest` | Each exchange flattens to CANDIDATE then COACH with sequential `turnIndex`; coach rationale follows the replayed question cursor through follow_up/advance/clamp; `"end"` reply and question-less sessions carry no rationale; empty history → empty transcript |
| `SessionCompletedPublisherTest` | Real broker + Redis, own topic per run: record read back raw — key = event `sessionId`, no `__TypeId__` header, ISO-8601 timestamps, exact transcript field names/values; Redis session deleted after publish; the same Redis session published twice gets two different ids |
| `SessionCompletedPublisherBrokerDownTest` | Broker unreachable → publish fails in ~5s (bounded `max.block.ms`) and the transcript stays in Redis |
| `TurnDecisionPromptTest` | Opening prompt says nothing has been asked and offers only Q1; later prompts show the already-asked question and the next one; LAST flag appears only once the last question has been asked |
| `TurnDecisionServiceTest` | **Real Groq**: opener asks Q1 and leaves the cursor on it; a complete answer advances to Q2 instead of re-asking Q1; answering the last question ends the interview; at the follow-up cap a vague answer advances (count resets) instead of probing again; the last question at its cap ends |
| `TurnActionPolicyTest` | Every row of the allowed-actions table; cap resets on the next question; safety cap is `1 + 3N` and still stops a guard-bypassing history; no-questions sessions keep the fixed cap of 8 |
| `TurnDecisionGuardTest` | Stub Groq scripted to break the rules: a 4th follow-up and an `advance` on the last question are rejected and the compliant retry accepted; a never-complying model can't get a disallowed action through; action normalised to lower case |
| `TurnDecisionRateLimitTest` | Stub Groq through the real Spring AI client: short Retry-After waited out then succeeds; Retry-After beyond the budget fails in <1s; repeated 429s without Retry-After give up inside the budget |

No automated test exists for `TurnDecisionService` with a mocked `ChatClient` (the stub-Groq and
real-Groq tests above cover it end to end), `InterviewSessionRepository` (would need embedded Redis or a fake
`ReactiveRedisTemplate`), `WhisperClient`/`PiperClient`/`QuestionServiceClient` (would need
WireMock), the WebSocket handler itself (would need a reactive WebSocket test client), or either
JWT filter in common-security. That gap is still real — everything below was verified by hand,
once, against a real local stack, not by a repeatable test suite.

### Manually verified, end-to-end (real whisper.cpp, Piper, Redis, Groq — this session only)

| Scenario | Result |
|---|---|
| Multi-turn happy path: connect, several turns, transcript accuracy (via `redis-cli`), audible TTS | Pass |
| Missing / invalid / expired token on handshake → rejected | Pass (WS close code 1008 — see "Rejection close code" note below) |
| Valid token for a different user, same `sessionId` → rejected | Superseded — see the question-set-aware row below. The old client-supplied `sessionId` no longer exists as a concept at all (see "Session identity"). |
| **Question-service integration, full live pass (this session)**: real question set fetched at handshake; `"advance"` moves `currentQuestionIndex` through it with the exact next question's text asked each time; reaching the last prepared question turns an `"advance"`-equivalent decision into `"end"` with a real closing remark (not another question), clean WS close code 1000; exchange-count-based `"end"` (exchange 6) still fires on its own, independent of the question list, even mid-list; reconnecting with the same token + `questionSetId` after a full voice-orchestrator process kill+restart resumes the same Redis session (`turnCount`, `currentQuestionIndex`, `history` all intact); missing `questionSetId` → WS close 1008 "questionSetId required"; malformed (non-UUID) `questionSetId` → WS close 1008 "questionSetId must be a UUID"; a different user's token with someone else's real `questionSetId` → WS close 1008 "question set not found or not owned" | **Pass, all sub-scenarios** — see "Question-set-aware prompting" and "Reaching a clean end state" above for details. Required fixing two real bugs first — see "Two real bugs found and fixed by this live-testing pass" above — without which no question-set-backed session could be created at all. |
| Piper down → fallback error frame, turn not committed | Pass |
| whisper.cpp down → fallback error frame, turn not committed, no hang | Pass |
| Kill + restart voice-orchestrator mid-session, reconnect same `sessionId` | Pass — history and `turnCount` survived in Redis, next turn showed continuity |
| Two concurrent sessions (different users) | Pass — separate Redis keys, correct `ownerEmail` each, no cross-contamination |
| Short single-word utterance ("Yes") | Pass — VAD flushes correctly, one turn |
| Mid-sentence thinking pause (~1.2s) | **Failed before the `SILENCE_HOLD_MS` fix** — utterance split into two turns. Fixed and re-verified: 1200ms pause (under the new 1500ms threshold) → 1 turn, no split; 1800ms pause (over threshold) → 2 turns, split still occurs as intended |
| Real end-to-end turn latency (candidate stops talking → audio starts) | Pre-fix (`SILENCE_HOLD_MS=700`): median ~1.9s, range 1.8-2.4s (9 samples). Post-fix (`SILENCE_HOLD_MS=1500`): median ~3.1s, range 2.5-4.5s (6 samples) — confirms the ~800ms-plus latency cost of the pause fix is real |
| **Hand-off to session-history-service (2026-09-30)**: scripted spoken interview via `scripts/voice_ws_test_client.py` against real whisper.cpp/Piper/Groq/question-service/Kafka and a running session-history-service | **Pass.** First connection dropped after 5 turns on a Groq 429 (tokens-per-minute) — correctly published nothing and left the session resumable; reconnect resumed it, model chose `"end"`, 14 turns (all 7 exchanges, both connections) published, Redis key deleted, session-history-service stored it and served grounded per-question feedback via `GET /sessions/{id}`. Surfaced the question-cursor off-by-one below (item 9). |
| **Cursor fix re-run (2026-09-30)** | **Pass for the fix**: one connection, 8 exchanges, clean 1000 close, 16 turns published, Redis cleared, feedback stored. Opener asked Q1 with Q1's rationale; every coach turn's rationale matched the question actually being discussed. Only Q1–Q3 were reached — four follow-ups on Q2 (scripted answers couldn't adapt to them) used up the 8-exchange cap (item 10). No 429 occurred, so the turn budget was only exercised by `TurnDecisionRateLimitTest`. |
| **Follow-up cap live run (2026-09-30)**: 3-question fixture set, vague answers on Q1 | **Pass**: all 3 questions covered in 9 exchanges on one connection (clean 1000 close); follow-up count reset on every advance; Q3 (last) took 3 follow-ups, leaving `end` the only allowed action, and the model ended; rationales matched on every coach turn; 18 turns published, Redis cleared, feedback stored. No guard rejection was needed — the model stayed within the listed actions. The mid-question cap wasn't hit live (the model advanced on its own after one follow-up) — covered by `TurnDecisionServiceTest`/`TurnDecisionGuardTest`. |
| Clean interview end state | Was entirely missing (no `"end"` action existed); added and verified live across 3 sessions — model chose `"end"` on an explicit candidate cue each time, WebSocket closed with code 1000 (normal closure) each time. The later turn-count-in-prompt change (see "Reaching a clean end state") has **not yet** been re-verified live |
| **Container pass through the gateway (2026-10-19)**: compose stack, `ws://localhost:8080/voice/session`, CPU-only whisper container, scripted `say` audio at 16 kHz | **Pass for the pipeline, not for coverage.** Handshake ack, whisper transcripts accurate (one miss: "idempotent" heard as "eat empotent"), reply audio valid (22.05 kHz mono WAV, 1-3 frames per reply), reconnect with the same token + `questionSetId` resumed the Redis session, and the model chose `"end"` on a wrap-up cue (socket 1000, `session-completed` published, Redis key deleted, `/sessions` showed a `COMPLETED` session with a 14-turn transcript and feedback). Whisper alone took 0.9-1.3s for a 12s utterance (measured on the compose network). The container has `SILENCE_HOLD_MS = 1500` compiled in (checked with `javap` on the jar copied out of the running container; it is a constant, not an env var). |
| **Question coverage, container (2026-10-19, superseded by the 2026-10-20 runs below; ran with 3 follow-ups per question)**: 7-question set, answers written for each question, no closing cue | **Q7 was never reached; no `"end"` without a cue.** Each question drew 2 follow-ups and then an `advance` on the third answer (the follow-up cap works), even on strong matched answers, so the first 19 exchanges covered Q1-Q6 and an interview that covers all 7 needs roughly 20+ exchanges. That is well past `TARGET_MAX_EXCHANGES = 8`, which is prompt guidance only; the model did not end by exchange 8 or at 19. In the first run (7 exchanges, closing cue sent) only Q1 and Q2 were asked. Exchanges past ~19 failed: the log shows 81 HTTP 429s (Groq tokens-per-minute cap, `openai/gpt-oss-120b`), `turnCount` stuck at 19 and 12 of 18 utterances in the last run got the fallback error frame after 14-20s of retries; the session stayed open in Redis. The growing history in each turn prompt is a likely contributor, not confirmed. |
| **Scripted interviews through the gateway, `strong` (2026-10-20)**: `scripts/voice_interview_run.py strong`, compose stack, 2 follow-ups per question, Groq | **Pass (all four checks).** 14 exchanges: Q1-Q7 all asked in order, model chose `end` on Q7 (socket 1000), no `end` before the last question. Strong answers still drew follow-ups on Q3, Q6 and Q7 (two each), so coverage took 14 exchanges, not 8. 5 exchanges returned the fallback error frame (Groq rate limit); the script waited 30s and resent, each recovered. |
| **`vague` (2026-10-20)**: same harness, vague answers | **Pass (all checks).** Q1-Q6 each `advance, follow_up, follow_up`, Q7 `advance, follow_up, follow_up, end`; ended at exchange 22 (the safety cap), socket 1000. 9 fallback error frames, all recovered by resend; nothing is committed on a failed turn, so counts were unaffected. Closes the gap from commit `331fcdd`, where the strong and vague end-to-end counts were untested after Groq's daily token limit ran out. |
| Reply latency in the container (2026-10-19) | 2.1-4.8s from the **flush** (end of the 1.5s silence) to first reply audio, over 18 clean turns across three runs (failed turns excluded); add 1.5s for time from the end of speech. Not directly comparable to the `median ~3.1s, range 2.5-4.5s` row above, whose clock start isn't recorded and which ran whisper with Metal on the host. Includes whisper (~1s here), the Groq turn decision and Piper; the split between the last two was not measured. |
| **Re-verification after the JSON-output change (2026-11-29)**: `voice_interview_run.py strong`, compose stack through the gateway, branch `spring-ai-improvements` | **Pass (all four checks).** 10 exchanges: Q1-Q5 advanced on the first answer, Q6 took two follow-ups, Q7 advanced then `end` (socket 1000). No error frames. One Groq request per turn now (was two with the tool call): 10 turn-decision calls, 13,164 tokens (1,055-1,764 per turn, growing with history). |
| **`vague` (2026-11-29)**: same harness and stack | **Pass (all checks).** Q1-Q7 each `advance, follow_up, follow_up`, ended at exchange 22 with `end` on Q7, socket 1000. 2 fallback frames at exchange 9 (Groq rate limit), both recovered on resend. 22 turns, 33,308 tokens; the first 14 exchanges cost 17,810. |
| **Bad key (2026-11-29)**: `voice_interview_run.py fail`, voice-orchestrator restarted with an invalid `GROQ_API_KEY` | **Pass (all six checks).** Groq answers HTTP 401; the turn fails at the decision stage after ~4s (`voice_turn ... outcome=error failedStage=decision`), the candidate gets the fallback message, no audio, socket stays open, Redis session kept with `turnCount` 0, and a second utterance gets the fallback again. Each turn still makes 4 attempts at a 401 (~50ms each) although retrying cannot fix it. |
| **Groq quota exhausted mid-interview (2026-11-29)**: a third `strong` run hit Groq's daily token limit at exchange 10 | **The turn path held.** 23 fallback frames over ~13 minutes (`a 777000ms rate-limit wait would exceed the 20s turn budget`), nothing committed; once Groq accepted requests again the same exchange completed and the model ended the interview. session-history's feedback then got 429s on all 6 attempts and the event was skipped, so that session has no feedback (see the hand-off section). |
| **Stage latency (2026-11-29)**, from the `voice_turn` lines of the strong and vague runs: 32 successful turns, compose stack, CPU-only whisper container | Measured from the flush (end of the 1.5s silence hold): whisper transcription median 2.3s (p90 3.3s), Groq turn decision median 1.0s (p90 1.5s), Piper to the first sentence's audio median 0.8s (p90 1.8s); flush to first audio median 4.3s (p90 6.0s, max 9.7s). Whisper on CPU is the largest share; host whisper with Metal (`WHISPER_BASE_URL`) is the first thing to try. |

This table is a point-in-time record of one manual pass, not a substitute for the automated tests
this section still lacks — update or re-verify it the next time this pipeline is tested live.

---

## Cost and latency logging

Two log lines, both one line per event, with ids and numbers only, never prompt, transcript or
reply text:

- `llm_usage callSite=<feature> model=... outcome=ok promptTokens= completionTokens= totalTokens= durationMs=`
  for every ChatClient call (common-ai's `TokenUsageLoggingAdvisor`, in every Groq-using service). A
  failed call logs `outcome=error error=<ExceptionClass> durationMs=` and no token counts; the
  exception message is left out because it can carry provider response text. Each retry attempt is
  its own line. Feature labels here: `turn-decision`; elsewhere `extract-requirements`,
  `judge-requirement`, `score-compatibility`, `generate-questions`, `generate-feedback`.
- `voice_turn questionSet=<uuid> exchange=<n> outcome=ok|error|no_speech sttMs= decisionMs= firstAudioMs=
  audioDoneMs= savedMs= totalMs= sentences= audioBytes= action=` (or `failedStage= error=`), one per
  spoken turn, logged by `VoiceWebSocketHandler` via `TurnTimer`. Each mark is cumulative ms since the
  utterance was flushed; an unreached stage is -1. The session id is deliberately not logged: it
  contains the candidate's email.

Summing `totalTokens` per `callSite`, and differencing the `voice_turn` marks, gives the cost and
latency figures in the README and in the 2026-11-29 rows of the Testing table.

---

## Things worth keeping in mind when changing this service

1. **Naming vs. reality**: the pom dependency and comments say "OpenAI," the config points at
   Groq, and the actual voice work (STT/TTS) is done by two local servers unrelated to either —
   don't assume "OpenAI" anywhere in this module means audio.
2. **No `SecurityConfig`, and none is needed** — the reactive `WebFilter` self-registers. Don't
   add a `SecurityWebFilterChain` here reflexively just because every servlet sibling has a
   `SecurityConfig`; the pattern genuinely differs for WebFlux.
3. **`ReactiveJwtAuthenticationFilter` has no consumer in this service today** — the actual
   authorization logic lives entirely in `VoiceWebSocketHandler`. If a future plain REST endpoint
   is added to this service, that's the point where the filter's Reactor-context identity would
   finally need to be read (via `ReactiveSecurityContextHolder.getContext()` in that endpoint's
   handling chain).
4. **Streaming TTS/turn-decision infrastructure exists but is dormant** — `SentenceBoundaryBuffer`
   and `speakStream()` are ready for when `TurnDecisionService` produces token-by-token output;
   the current code path is the non-streaming `speak()`/`SentenceSplitter` combination.
5. **Only `"end"` hands a session to session-history-service** — see "Hand-off to
   session-history-service". The old `SessionHistoryPersister` placeholder is gone.
6. **The interview end condition is code-enforced for question-backed sessions** — see "Current
   ending model". The answer to the last question always ends the interview. Sessions with no
   prepared questions still end on the model's judgment, with a fixed cap of 8.
7. **Session identity changed from a client-supplied id to `ownerEmail + "::" + questionSetId`.**
   There is no more `sessionId` query param — a WS connection now requires `questionSetId`
   instead, and question-service must be reachable during every handshake (see "Question-service
   integration"). Don't reintroduce a free-standing client-chosen `sessionId` without also
   reconciling how it'd interact with this identity scheme. **Live-verified**: missing/malformed
   `questionSetId` and a different owner's real `questionSetId` are all cleanly rejected (WS close
   1003) — see "Testing" above.
8. **`SILENCE_HOLD_MS` (1500ms) is a deliberately imperfect trade-off**, not a solved problem — see
   "Audio processing details" above. Don't casually lower it back toward 700ms without re-running
   the mid-thought-pause test that caught the original bug.
9. **`currentQuestionIndex` means "the prepared question most recently asked".** The opening
   exchange always lands on question 1 (`InterviewSessionState.nextQuestionIndex`), and the opening
   prompt says nothing has been asked yet. Before this (found live 2026-09-30, fixed the same day)
   the model opened with an `"advance"` that asked question 1 but moved the cursor to 2, so the
   cursor ran one ahead for the whole interview: the last prepared question was never asked and
   published rationales were shifted by one. Later prompts label the question "currently being
   discussed — already asked" so the model advances past it rather than re-asking it.
10. **Follow-ups are capped per question, not per interview** — see "Current ending model". The
    earlier 8-exchange cap let one heavily probed question crowd out the rest (seen live
    2026-09-30); that cap is now only a safety net, sized from the question count.
11. **Turn-decision time budget** (`turn-decision.max-turn-duration`, 20s): all attempts for one
    turn, 429 waits included, share it. A 429 waits out Groq's Retry-After (kept by
    common-ai's `GroqErrorHandlingAutoConfiguration`) or 2s/4s/8s, only if the wait fits;
    otherwise the turn fails fast into the "could you repeat that?" fallback with the connection
    still open. Before this, a turn stalled ~40s on 429s and the connection dropped.
12. **Tool parameter names depend on the parent pom's `-parameters` flag** (added 2026-09-30).
    Without it Spring AI sends `@Tool` parameters to the model as `arg0`/`arg1`.
    `TurnDecisionRateLimitTest` used to assert the real names, but turn decisions no longer use
    a tool (strict JSON-schema output since 2026-11-29). The flag still matters for the `@Tool`
    recorders in compatibility-service and question-service; compatibility-service's
    `ToolParameterNamesTest` now fails the build if it is lost.

## Build and run (host and Docker)

- **Packaging.** `voice-orchestrator` declares `spring-boot-maven-plugin`; its version
  (`${spring-boot.version}`) and the `repackage` execution come from the root `pom.xml`'s
  `pluginManagement` (the parent imports the Boot BOM, which carries dependency versions only, so
  before that block the jar had no `Main-Class`). `mvn package` produces
  `target/voice-orchestrator.jar`, runnable with `java -jar`.
- **Docker.** `docker/java-service.Dockerfile` (`--build-arg SERVICE=voice-orchestrator`) builds and
  runs it as a non-root user; `docker compose up --build` runs it with Redis, Kafka, the other
  services, whisper.cpp and Piper. Only the gateway (8080) is published; the WebSocket is reached at
  `ws://localhost:8080/voice/session?...`, and the gateway raises Reactor Netty's WebSocket frame cap
  to 2 MB because one Piper sentence is a frame of 300 KB or more.
- **Exposure.** Redis (`127.0.0.1:6379`), Kafka (`127.0.0.1:9092`) and Postgres (`127.0.0.1:5436`) are
  bound to loopback only. Redis has no password and holds session state and the gateway's rate-limit
  counters, so it must not be reachable from the LAN. Host runs still use `localhost`; containers use
  the compose names.
- **Sidecars, pinned.** whisper.cpp is built from commit `642b5d3260e020c2fc6f34a9569d10ddd7672963`
  (the local checkout, `v1.9.3-78-g642b5d32`; `WHISPER_COMMIT` build arg, fetched shallow by SHA) with
  `base.en` baked in, serving on 8090. Piper is the official server from `piper-tts[http]==1.8.0` with
  `en_US-lessac-medium`, serving on 8091. Containerized whisper is CPU-only (see the whisper note above).

---

## Keeping this document current

When you change something structural — a new endpoint, a security fix, a new pipeline stage, or
if `session-history-service` lands and this service starts calling it — update the relevant
section above in the same commit/PR. Treat drift between this file and the code as a bug.
