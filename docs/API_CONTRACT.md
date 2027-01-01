# CallBack API contract (frontend)

Everything the UI can reach goes through the gateway at `http://localhost:8080`: 19 REST endpoints and one WebSocket.

**Sources.** The route list comes from `gateway/src/main/resources/application.yml`. Every endpoint was called through the gateway against the running `docker compose` stack on 2026-11-29 (captured at commit `a4364f0` plus working-tree changes that were later committed as `fcb4a2a`/`ac8a876`/`fcd35a3`; those commits touch logging, a resume storage-path setting and test scripts only, not the HTTP or WebSocket contract). §2 CORS describes the gateway change made after the capture; it was verified live on the rebuilt gateway container. Sample responses are real captures. IDs, emails and tokens are replaced with placeholders such as `<jdId>`. Long text is trimmed with `…`.

**How each status code was confirmed:** ✅ = seen live through the gateway. 🧪 = covered by automated tests but not yet seen live. 📖 = read from the code but not triggered (it needs a dependency to fail, or the trigger costs too much). Anything not confirmed is listed in [What could not be confirmed](#what-could-not-be-confirmed).

---

## 1. Rules for every endpoint

### Routing

| Path prefix | Service |
|---|---|
| `/auth/**` | auth-service |
| `/jd/**`, `/resumes/**` | jd-resume-service |
| `/compatibility/**` | compatibility-service |
| `/questions/**` | question-service |
| `/sessions/**` | session-history-service |
| `/voice/**` | voice-orchestrator (WebSocket) |

Nothing else is routed. Each service's `/health` is **not** reachable through the gateway: `GET /health` returns the gateway's own 404.

### Authentication

- Every endpoint except `POST /auth/register` and `POST /auth/login` requires `Authorization: Bearer <token>`.
- The gateway itself does **not** check tokens. It only uses them to choose a rate-limit bucket. Each service checks the token itself: a missing, malformed, expired or wrongly signed token gets **401 with an empty body** ✅.
- REST endpoints do **not** accept the token as a `?token=` query parameter: `GET /auth/me?token=…` returns 401 ✅. Only the WebSocket uses the query parameter.
- Tokens are RS256 JWTs. `sub` is the user's email. They are valid for **24 h**: `expiresAt` comes back from login. There is **no refresh endpoint and no logout endpoint**. When a token expires, send the user back to login.
- Ownership: every resource belongs to the email in the token. Another user's resource returns **404**, exactly like a resource that does not exist ✅. The UI cannot tell the two apart, and should not try.

### Formats

- JSON requests need `Content-Type: application/json`. Without it you get **415** ✅.
- Timestamps are ISO-8601 UTC strings. The number of fractional digits varies (`…09.743174800Z` on create, `…09.743175Z` on read), so parse them, never compare them as strings.
- IDs are UUID strings. A path ID that is not a UUID gets **400** ✅.
- Three endpoints return **`text/plain`**, not JSON: `GET /auth/me`, `GET /jd/{id}/text` and `GET /resumes/{id}/text`. The login failure body is also `text/plain`.

### Error body

Most 4xx/5xx responses use Spring Boot's default error JSON:

```json
{"timestamp":"2026-11-29T15:11:11.487+00:00","status":400,"error":"Bad Request","path":"/jd"}
```

**There is no `message` field and no per-field validation detail.** A 400 never tells you which field failed. Validate on the client using the rules below, and pick user-facing text from the status code plus the endpoint. Exceptions to this shape:

| Case | Body |
|---|---|
| 401 from any service | empty |
| 401 from `POST /auth/login` | `text/plain`: `Invalid email or password` |
| 429 rate limited | empty |
| 413 upload too large | empty |
| 404 on an unrouted path (gateway) | `{"timestamp":…,"path":"/health","status":404,"error":"Not Found","requestId":"91efe061-113"}` |

### Rate limiting

This applies to every route, including the WebSocket upgrade. It is a Redis token bucket with **burst 10, refill 5 requests/s**. The bucket is per user when a valid token is present, and per client IP otherwise.

- Every response that passes the limiter carries `X-RateLimit-Remaining`, `X-RateLimit-Burst-Capacity: 10`, `X-RateLimit-Replenish-Rate: 5` and `X-RateLimit-Requested-Tokens: 1`.
- Over the limit: **429, empty body, no `Retry-After`** ✅. Fifteen parallel requests from one user gave ten 200s and five 429s, and a second user was unaffected. Wait about 1 s and retry. Avoid firing many parallel requests on page load (for example one per list item).

### Status codes common to every authenticated endpoint

| Code | Trigger |
|---|---|
| 401 ✅ | No token, malformed or expired token, bad signature. Empty body. → send to login |
| 429 ✅ | Rate limit (see above) |
| 405 ✅ | Wrong method, e.g. `DELETE /jd`. Has an `Allow` header |
| 500 📖 | Unhandled server error (default error JSON) |
| 502/503/504 📖 | Gateway cannot reach the service. Not triggered (see the unconfirmed list) |

---

## 2. CORS

CORS is configured once, in the gateway (`spring.cloud.gateway.server.webflux.globalcors` in `gateway/src/main/resources/application.yml`). No service sends CORS headers of its own.

| Setting | Value |
|---|---|
| Allowed origins | `CORS_ALLOWED_ORIGINS` env var, comma-separated. Default: `http://localhost:5173,http://localhost:3000` |
| Allowed methods | `GET, POST, OPTIONS` |
| Allowed request headers | `Authorization, Content-Type` |
| Exposed response headers (readable from JS) | `Location`, `X-RateLimit-Remaining`, `X-RateLimit-Burst-Capacity`, `X-RateLimit-Replenish-Rate`, `X-RateLimit-Requested-Tokens` |
| Credentials | off. Auth is a bearer header, so use `fetch` without `credentials: 'include'` |
| Preflight cache | `max-age` 3600 s |

Live behaviour on the rebuilt compose stack (2026-11-29, default origins):

| Request | Result |
|---|---|
| Preflight from `http://localhost:5173` or `http://localhost:3000`, method `POST`/`GET`, headers `authorization, content-type` | **200** from the gateway itself ✅, with `Access-Control-Allow-Origin: <that origin>`, `Allow-Methods: GET,POST,OPTIONS`, `Allow-Headers: authorization, content-type`, `Max-Age: 3600` and the `Expose-Headers` above. The preflight never reaches a service |
| Preflight from any other origin, for another method (`DELETE`), or asking for another header (`x-custom`) | **403**, empty body ✅ |
| Preflight to an unrouted path (e.g. `/health`) | **403** ✅ |
| Actual request from an allowed origin | Normal response plus `Access-Control-Allow-Origin` and `Access-Control-Expose-Headers` ✅. Error responses carry them too: **401, 413 and 429** were all checked ✅, so browser code can read the status and the `X-RateLimit-*` headers |
| Actual request from any other origin | **403**, empty body, before it reaches a service ✅ |
| No `Origin` header (curl, server-to-server), or `Origin: http://localhost:8080` (same origin) | Unaffected, no CORS headers ✅ |
| Gateway's own 404 for an unrouted path, from an allowed origin | 404 **without** `Access-Control-Allow-Origin` ✅. A browser reports it as a network error, not a 404 |
| WebSocket `/voice/session` upgrade | No `Origin`: opens ✅. `Origin: http://localhost:5173`: opens and sends the ack ✅. `Origin: http://evil.test`: **HTTP 403 at the handshake** ✅. This is a real HTTP failure (the browser fires `onerror`, then `onclose` with 1006), unlike the 1008 closes in §9 |

- **Preflights don't count against the rate limit** ✅: 25 parallel preflights all got 200, and the next real request still had `X-RateLimit-Remaining: 9`.
- To serve the frontend from another origin, add it to `CORS_ALLOWED_ORIGINS` (e.g. in `.env`) and restart the gateway.

Also covered by `gateway/src/test/java/com/callback/gateway/GatewayCorsTest.java` (real gateway, stub backend). Before this config existed, every preflight got 403 and no response carried `Access-Control-Allow-Origin`.

---

## 3. Auth

### `POST /auth/register` (public)

| Field | Type | Rules |
|---|---|---|
| `email` | string | required, not blank, valid email |
| `password` | string | required, not blank, **at least 8 characters**, **at most 72 bytes in UTF-8** (bcrypt's limit; with non-ASCII characters that is fewer than 72 characters) |

`201 Created` ✅
```json
{"id":"<userId>","email":"user@example.com","createdAt":"2026-11-29T15:10:48.169392220Z"}
```

| Code | Trigger |
|---|---|
| 201 ✅ | Created. Registering does **not** log the user in: call `/auth/login` next |
| 400 ✅ | Any validation rule broken, or malformed JSON |
| 409 ✅ | Email already registered |
| 415 ✅ | Missing `Content-Type: application/json` |
| 429 ✅ | Rate limit (per IP, since no token) |

### `POST /auth/login` (public)

| Field | Type | Rules |
|---|---|---|
| `email` | string | required, not blank, valid email |
| `password` | string | required, not blank |

`200 OK` ✅
```json
{"token":"eyJhbGciOiJSUzI1NiJ9.<…>","expiresAt":"2026-11-30T15:10:53Z"}
```

| Code | Trigger |
|---|---|
| 200 ✅ | Store `token`, and use `expiresAt` to know when to log out |
| 400 ✅ | Blank or invalid email, blank password |
| 401 ✅ | Wrong password **or** unknown email (the same response for both). Body is `text/plain` `Invalid email or password` |
| 429 ✅ | Rate limit |

### `GET /auth/me` (auth)

`200 OK`, **`text/plain`** ✅: the email from the token, as bare text.
```
user@example.com
```
Codes: 200 ✅, 401 ✅.

---

## 4. Job descriptions

### `POST /jd` (auth)

| Field | Type | Rules |
|---|---|---|
| `rawText` | string | required, not blank. No maximum length is enforced in code |
| `role` | string | required, not blank |
| `company` | string | optional, may be omitted or `null` |

`201 Created` ✅
```json
{"id":"<jdId>","role":"Senior Backend Engineer","company":"Acme Payments","createdAt":"2026-11-29T15:11:09.743174800Z"}
```
Codes: 201 ✅, 400 ✅ (blank `role`/`rawText`, bad JSON), 401 ✅, 415 ✅, 429 ✅.

### `GET /jd` (auth)

`200 OK` ✅: the caller's JDs. No pagination, no guaranteed order, `[]` when empty.
```json
[{"id":"<jdId>","role":"Senior Backend Engineer","company":"Acme Payments","createdAt":"2026-11-29T15:11:09.743175Z"},
 {"id":"<jdId2>","role":"Throwaway","company":null,"createdAt":"2026-11-29T15:11:09.954578Z"}]
```
Codes: 200 ✅, 401 ✅.

### `GET /jd/{id}` (auth)

`200 OK` ✅. Same shape as one list item. The raw text is **not** included; it has its own endpoint.

Codes: 200 ✅, 400 ✅ (id not a UUID), 401 ✅, 404 ✅ (not found, or another user's).

### `GET /jd/{id}/text` (auth)

`200 OK`, **`text/plain`** ✅: the `rawText` exactly as submitted.
```
We are hiring a Senior Backend Engineer to build payment services in Java and Spring Boot. Requirements: …
```
Codes: same as `GET /jd/{id}`.

---

## 5. Resumes

### `POST /resumes` (auth, multipart)

`Content-Type: multipart/form-data`, with one part named **`file`**.

| Rule | Result |
|---|---|
| Part missing | 400 ✅ |
| Empty file | 400 ✅ |
| Larger than **5 MB** (5,242,880 bytes) and up to 10 MB | 400 ✅ |
| Whole request larger than **10 MB** | **413, empty body** ✅ |
| Part's declared `Content-Type` not `application/pdf` or `application/vnd.openxmlformats-officedocument.wordprocessingml.document` (.docx) | 400 ✅ |
| Body not multipart (e.g. JSON) | 415 ✅ |

Notes for the UI:
- The type check reads the part's **declared** `Content-Type`; the file content is not inspected. Browsers set it from the file extension, so a `.doc`, `.txt` or image is rejected, but **a corrupt file named `.pdf` is accepted (201)**. Its extracted text is then empty: `GET /resumes/{id}/text` returned 200 with a 0-byte body ✅. If you want to warn the user, check whether that text is empty after upload.
- Validate size and type on the client (5 MB, PDF/DOCX), because the 400 does not say which rule failed.

`201 Created` ✅
```json
{"id":"<resumeId>","originalFilename":"sample-resume.pdf","contentType":"application/pdf","fileSizeBytes":912,"uploadedAt":"2026-11-29T15:11:17.540814887Z"}
```
Codes: 201 ✅, 400 ✅, 401 ✅, 413 ✅, 415 ✅, 429 ✅, 500 📖 (the file could not be written to storage).

### `GET /resumes` (auth)

`200 OK` ✅: the caller's resumes in the same shape. No pagination, `[]` when empty. Codes: 200 ✅, 401 ✅.

### `GET /resumes/{id}` (auth)

`200 OK` ✅: one resume in the same shape (metadata only). Codes: 200 ✅, 400 📖 (id not a UUID, same handling as `/jd`), 401 ✅, 404 ✅.

### `GET /resumes/{id}/text` (auth)

`200 OK`, **`text/plain`** ✅: the text extracted at upload. It may be empty (see above).
```
Jane Doe
Senior Software Engineer
…
Skills: Spring Boot, PostgreSQL, Kafka, AWS, Docker, Kubernetes.
```
Codes: same as `GET /resumes/{id}`. There is **no endpoint to download the original file and none to delete a resume or JD**.

---

## 6. Compatibility analysis (asynchronous)

### `POST /compatibility/analyze` (auth)

| Field | Type | Rules |
|---|---|---|
| `jdId` | UUID | required. Must be the caller's own JD |
| `resumeId` | UUID | required. Must be the caller's own resume |

`202 Accepted` ✅, with a `Location: /compatibility/<analysisId>` header (relative path).
```json
{"analysisId":"<analysisId>","status":"PENDING"}
```

| Code | Trigger |
|---|---|
| 202 ✅ | Queued. Poll `GET /compatibility/{analysisId}` |
| 400 ✅ | `jdId` or `resumeId` missing or null, bad JSON |
| 401 ✅ / 📖 | No or bad token ✅. Also 📖 if jd-resume-service rejects the forwarded token |
| 404 ✅ | JD or resume not found, or not owned. The body does not say which one |
| 502 📖 | jd-resume-service failed or could not be reached |
| 503 📖 | The analysis could not be queued (Kafka down). The analysis row is saved as `FAILED` with reason `Could not queue analysis` |
| 429 ✅ | Rate limit |

### `GET /compatibility/{id}` (auth)

Poll this until `status` is `COMPLETED` or `FAILED`. Statuses: `PENDING` → `IN_PROGRESS` → `COMPLETED` | `FAILED`. Scores, `suggestions`, `overallScore` and `verdict` are **`null` until `COMPLETED`**. `suggestions: []` means "no gaps found", while `null` means "not scored". `failureReason` is set only when `FAILED`.

**Timing observed:** 2 min 36 s from 202 to `COMPLETED`, with embeddings on local Ollama. Poll every 3–5 s with a long overall timeout (several minutes). Also keep the rate limit in mind.

`200 OK`, in progress ✅
```json
{"id":"<analysisId>","jdId":"<jdId>","resumeId":"<resumeId>","status":"IN_PROGRESS","failureReason":null,
 "skillsOverlap":null,"experienceMatch":null,"keywordCoverage":null,"semanticSimilarity":null,
 "suggestions":null,"createdAt":"2026-11-29T15:12:24.553689Z","completedAt":null,
 "overallScore":null,"verdict":null}
```

`200 OK`, completed ✅
```json
{"id":"<analysisId>","jdId":"<jdId>","resumeId":"<resumeId>","status":"COMPLETED","failureReason":null,
 "skillsOverlap":80,"experienceMatch":85,"keywordCoverage":70,"semanticSimilarity":75,
 "suggestions":[
   {"jdRequirement":"Spring Boot microservices","suggestion":"Your resume shows a Spring Boot application but no microservices. Lead with the Spring Boot work, and mention microservices only if it is true."},
   {"jdRequirement":"PostgreSQL query tuning","suggestion":"Not shown in your resume: PostgreSQL query tuning. Add it only if it is true, or build that experience first."}
 ],
 "createdAt":"2026-11-29T15:12:24.553689Z","completedAt":"2026-11-29T15:15:00.960214Z",
 "overallScore":78,"verdict":"AVERAGE"}
```
Scores are integers (0–100 in every sample seen). The live response had 5 suggestions; this sample shows 2, with illustrative text. A suggestion only reframes what the resume shows or says it is not shown. The server replaces a suggestion that claims years or unmentioned technology as the candidate's own with the plain "not shown in your resume" text; the gap stays listed.

**`overallScore` and `verdict`** are computed by the server each time the analysis is read. They are not stored.

- `overallScore` (integer): the average of `skillsOverlap`, `experienceMatch`, `keywordCoverage` and `semanticSimilarity`, rounded to the nearest integer, halves up (77.5 → 78).
- `verdict`:

| `verdict` | Rule |
|---|---|
| `STRONG` | `overallScore` ≥ 80 |
| `AVERAGE` | `overallScore` 50–79 |
| `LOW` | `overallScore` < 50 |

- **Skills override:** `verdict` is `LOW` whenever `skillsOverlap` < 40, whatever `overallScore` is. `overallScore` itself is not changed.
- **Null rules:** both are `null` while `PENDING` or `IN_PROGRESS`, when `FAILED`, and if any of the four scores is missing.

`200 OK`, failed ✅ (captured while the embedding service was unreachable)
```json
{"id":"<analysisId>","jdId":"<jdId>","resumeId":"<resumeId>","status":"FAILED",
 "failureReason":"The embedding service returned an error or could not be reached; submit the analysis again later",
 "skillsOverlap":null,"experienceMatch":null,"keywordCoverage":null,"semanticSimilarity":null,"suggestions":null,
 "createdAt":"2026-11-29T15:11:42.404580Z","completedAt":"2026-11-29T15:11:43.013897Z",
 "overallScore":null,"verdict":null}
```

`failureReason` is human-readable and can be shown to the user as-is. The full set, from `AnalysisFailureReasons.java`:
- `Analysis could not be completed`
- `The AI provider's daily quota is used up; submit the analysis again later`
- `The AI provider rejected this service's API key`
- `The AI provider's per-minute rate limit was still hit after retrying; submit the analysis again later`
- `The AI provider returned an error or did not respond in time; submit the analysis again later`
- `The AI model did not return a usable result; submit the analysis again`
- `The embedding service returned an error or could not be reached; submit the analysis again later`
- `The vector database returned an error or could not be reached; submit the analysis again later`
- `Could not queue analysis`

A failed analysis is never retried by the server. "Retry" in the UI means a new `POST /compatibility/analyze`.

Codes: 200 ✅, 400 📖 (id not a UUID), 401 ✅, 404 ✅ (not found or not owned).

There is **no list endpoint** for analyses. Keep the `analysisId` on the client.

---

## 7. Question sets

### `POST /questions/generate` (auth, synchronous, uses the LLM)

| Field | Type | Rules |
|---|---|---|
| `jdId` | UUID | required. Must be the caller's JD |
| `compatibilityAnalysisId` | UUID | optional. If given, it must be the caller's analysis and **already `COMPLETED`**; its gaps then steer the questions |

`201 Created` ✅. It took **4.5 s** live, so show a loading state. It holds the request open for the whole LLM call, retries included.
```json
{"id":"<questionSetId>","jdId":"<jdId>","createdAt":"2026-11-29T15:15:22.319687375Z",
 "questions":[
   {"category":"technical","questionText":"Can you walk us through the architecture of a Spring Boot microservice you built, …?","rationale":"The JD requires 5+ years of Java and Spring Boot microservices experience. …"},
   {"category":"behavioral","questionText":"Tell me about a time you were on-call and had to respond to a critical production alert. …","rationale":"On-call experience with Prometheus/Grafana alerting is required and noted as a resume gap. …"},
   {"category":"role-specific","questionText":"What strategy would you use to design versioned REST APIs for a payment platform …?","rationale":"REST API versioning is a specific JD requirement and a noted gap. …"}
 ]}
```
The live response had 7 questions (3 technical, 2 behavioral, 2 role-specific); this sample is trimmed to 3. `category` values seen: `technical`, `behavioral`, `role-specific`. These are not enforced as an enum, so render unknown values safely. Questions are returned in interview order. A set has at most 7 questions and can have fewer.

| Code | Trigger |
|---|---|
| 201 ✅ | Created |
| 400 ✅ | `jdId` missing, bad JSON |
| 401 ✅ / 📖 | No or bad token ✅. Also 📖 if an upstream service rejects the forwarded token |
| 404 ✅ | JD not found or not owned ✅. Analysis not found or not owned ✅. The body does not say which one |
| 409 ✅ | The analysis is not `COMPLETED`: it is `FAILED` ✅, or `PENDING`/`IN_PROGRESS` 📖. For `FAILED`, tell the user to run a new analysis. For the others, wait and retry |
| 502 📖 | jd-resume-service or compatibility-service failed or could not be reached |
| 503 📖 | LLM provider daily quota exhausted |
| 500 📖 | The model did not produce a valid question batch after its retries |
| 429 ✅ | Rate limit |

### `GET /questions` (auth)

`200 OK` ✅: an array of question sets, each in the full shape above **including all questions**. No pagination, `[]` when empty. Codes: 200 ✅, 401 📖.

### `GET /questions/{id}` (auth)

`200 OK` ✅: one question set in the shape above. Codes: 200 ✅, 400 📖 (id not a UUID), 401 📖, 404 ✅.

---

## 8. Interview sessions (history)

A session appears here **only after an interview ends by the interviewer's `end` decision** (see §9). Interviews that end because the socket closed are not stored here. In the live run, the session was listed within about 2 s of the socket closing, and `feedback` was ready about 3 s after that.

### `GET /sessions` (auth)

`200 OK` ✅: summaries only. No pagination, `[]` when empty.
```json
[{"id":"<sessionId>","questionSetId":"<questionSetId>","status":"COMPLETED","startedAt":"2026-11-29T15:16:30.843451Z","endedAt":"2026-11-29T15:17:06.700230Z"}]
```
`status`: the enum is `COMPLETED | ABANDONED`, but **nothing in the code writes `ABANDONED`**, so expect only `COMPLETED`. An abandoned interview expires from Redis 48 hours after its last save and writes no history row. `startedAt` is when the interview's Redis session was first created (the first successful WebSocket connect for that question set), not when the first answer was given.

Codes: 200 ✅, 401 ✅.

### `GET /sessions/{id}` (auth)

`200 OK` ✅
```json
{"id":"<sessionId>","questionSetId":"<questionSetId>","status":"COMPLETED",
 "startedAt":"2026-11-29T15:16:30.843451Z","endedAt":"2026-11-29T15:17:06.700230Z",
 "transcript":[
   {"turnIndex":0,"speaker":"CANDIDATE","text":" Hi, I'm ready to start.\n","questionRationale":null},
   {"turnIndex":1,"speaker":"COACH","text":"Hello, thank you for joining us. Could you walk us through the architecture of a Spring Boot microservice you built …?","questionRationale":"The JD requires 5+ years of Java and Spring Boot microservices experience. …"},
   {"turnIndex":2,"speaker":"CANDIDATE","text":" Actually, I need to stop the interview now, please end it here, I have nothing more to\n add.\n","questionRationale":null},
   {"turnIndex":3,"speaker":"COACH","text":"Thank you for your time. We’ll be in touch soon. Have a great day!","questionRationale":null}
 ],
 "feedback":{
   "overallSummary":"The candidate terminated the interview before answering the technical question, …",
   "clarityScore":2,"structureScore":1,"technicalDepthScore":1,
   "createdAt":"2026-11-29T15:17:09.791790Z",
   "perQuestion":[{"questionText":"Could you walk us through the architecture of a Spring Boot microservice …?","feedbackText":"The candidate responded only with a request to end the interview, …"}]}}
```
- `speaker` is `CANDIDATE` or `COACH`. Turns alternate, starting with `CANDIDATE`.
- Candidate `text` is Whisper output with non-speech tags removed and whitespace collapsed. Sessions stored before this change still hold raw output (leading spaces, `\n`, tags), so keep trimming before display.
- `questionRationale` is set on a `COACH` turn that asked a prepared question, and `null` otherwise.
- Scores are integers 1–10 (validated server-side).
- **`feedback` is `null`** while it is still being generated, **permanently** when the transcript has no candidate answers, and **permanently if generation keeps failing**. session-history retries 5 times with backoff (2, 4, 8, 16, 32 s ≈ 62 s, `KafkaConsumerConfig`), then skips the event, and nothing generates the feedback later. This was seen live when the Groq daily quota ran out (`voice-orchestrator/ARCHITECTURE.md`, 2026-11-29). Poll for up to about 90 s after the session appears, then show "feedback unavailable".

Codes: 200 ✅, 400 📖 (id not a UUID), 401 ✅, 404 ✅.

---

## 9. Voice interview WebSocket

Sources: `VoiceWebSocketHandler`, `UtteranceBuffer`, `VoiceActivityDetector`, `TextToSpeechStreamer`, `TurnDecisionService`/`TurnActionPolicy`, `scripts/voice_interview_run.py`. It was exercised live through the gateway with a Python client: every rejection path, an oversized frame, and a full two-turn interview that ended normally.

### URL and query parameters

```
ws://localhost:8080/voice/session?token=<JWT>&questionSetId=<questionSetId>
```

| Param | Required | Notes |
|---|---|---|
| `token` | yes | The login JWT. **Must be the query parameter**: the handler does not read an `Authorization` header. It is checked only at connect time; a token that expires mid-interview does not end the socket |
| `questionSetId` | yes | UUID of a question set the token's user owns |

There is no separate session id. The interview is identified by **(user, questionSetId)**: reconnecting with the same pair resumes the same interview (see Reconnects).

### Audio the server accepts (client → server)

| Property | Value |
|---|---|
| Frame type | **Binary** WebSocket frames. Text frames are ignored |
| Encoding | **Raw PCM, signed 16-bit little-endian** (`s16le`) |
| Sample rate | **16,000 Hz** |
| Channels | **1 (mono)** |
| Container | **None: no WAV header.** The server concatenates the bytes as samples and adds its own WAV header before sending them to Whisper. A header would be read as audio |
| Frame size | **≤ 65,536 bytes per frame** (larger closes the socket with 1009 ✅). Recommended: 3,200 bytes = 100 ms, as the reference script sends. Use an even byte count |
| Negotiation | None. A different rate or format is not detected; it just produces bad transcription and wrong silence timing |

**End-of-utterance detection is done by the server. The client must keep streaming continuously, including during silence.**
- Each frame is classed as silence if its RMS is below 500 (on a 16-bit scale).
- Only about 500 ms of audio from before speech starts is kept; older silence is discarded.
- An utterance ends when it has had **≥ 300 ms of speech and then ≥ 1.5 s of continuous silence**. Only then does the server transcribe and reply.
- If the client stops sending frames when the user is quiet (for example a mic gate, or push-to-talk that sends nothing after release), **the turn never ends and the server never replies**. For push-to-talk, send ≥ 1.5 s of zero samples after release, as the reference script does (3 s).
- Background noise above the threshold also stops end detection.

**Audio sent while the server is processing or speaking is queued, not dropped.** Incoming frames are handled one at a time, so they become the start of the next utterance. That includes the interviewer's own voice picked up by the mic. Use echo cancellation (`getUserMedia({audio:{echoCancellation:true}})`) or mute capture while reply audio plays (📖 inferred from the `concatMap` in the handler; not tested live).

### Server → client messages

Binary frames are reply audio; every text frame is JSON with a `type` field. The text frames were
added after the live capture (voice-orchestrator `ClientMessages`) and are 🧪: covered by
`ClientMessagesTest` and `VoiceWebSocketHandlerFramesTest`, which drive the real handler, utterance
buffer and TTS streamer with stubbed whisper, Groq and Piper. The audio and the `error` frame are ✅.

| `type` | When | Fields |
|---|---|---|
| `session` | Once, right after connect | `sessionId` |
| `progress` | Right after `session`, on every connect including a resume | `exchange`, `questionIndex`, `questionCount`, `followUps`, `lastReply` |
| `state` | `"thinking"` as soon as an utterance is complete; `"listening"` once a reply has been fully sent and saved, or right after `"thinking"` if the utterance held no speech | `state` |
| `turn` | After the decision, **before** the reply audio | `exchange`, `heard`, `action`, `reply`, `questionIndex`, `questionCount`, `followUps` |
| `error` | The turn failed | `message` |

Field meanings:
- `exchange`: committed exchanges so far. In a `turn` frame, the number this turn will be (1 for the opener).
- `questionIndex`: **0-based** index of the prepared question being discussed; `questionCount` is how many there are (0 for a session without prepared questions, where `questionIndex` is always 0). Show "Question `questionIndex + 1` of `questionCount`".
- `followUps`: follow-ups already asked on the current question (at most 2).
- `action`: `advance` (moved to a new question; the opener is also `advance`), `follow_up` (same question, probing), or `end`.
- `heard`: what speech-to-text made of the candidate's answer, with non-speech tags removed and whitespace collapsed, for a "we heard: …" line. It can be wrong (Whisper once heard "idempotent" as "eat empotent").
- `reply`: the interviewer's full reply, for captions. The audio frames speak exactly this text, one sentence per frame.
- `lastReply` (in `progress`): the last interviewer reply, or `null` on a fresh interview. On a resume, show it as the pending question.

**1. Session: sent once, right after a successful connect** 🧪 (the frame itself is ✅; the `type` field is new)
```json
{"type":"session","sessionId":"user@example.com::<questionSetId>"}
```
The value contains the user's email, so do not log it or send it to analytics. The client needs nothing from it.

**2. Progress: right after `session`** 🧪
```json
{"type":"progress","exchange":3,"questionIndex":1,"questionCount":7,"followUps":1,"lastReply":"Could you give an example?"}
```

**3. Interviewer speech: binary frames** ✅
- Each binary frame is a **complete, self-contained WAV file** (44-byte RIFF header plus PCM) holding **one sentence**. Live: `RIFF/WAVE, PCM, 1 channel, 22,050 Hz, 16-bit`. The rate comes from the Piper voice model, so **read it from the header**; do not hard-code it.
- A reply is 1..N frames, one per sentence, sent in order as each is synthesized. Live replies were 2 frames (76 KB + 455 KB) and 3 frames (57 + 61 + 40 KB). The first frame arrived about 3 s after the end of the candidate's utterance.
- Frames can be large: one sentence ≈ 44 KB per second of speech, and 300 KB+ is common. The gateway allows up to 2 MB per frame in this direction. Set the client's max message size accordingly (the browser `WebSocket` has no such limit).
- Play the frames back to back, in order: decode each with `AudioContext.decodeAudioData`, then queue the results.
- **End of reply:** `{"type":"state","state":"listening"}` follows the last frame of a reply 🧪. After an `end` turn the socket closes with 1000 instead. (Before these frames existed, the only option was to treat about 6 s with no new frame as the end.)

**4. One turn, in order** 🧪
```text
{"type":"state","state":"thinking"}          utterance complete; reply ~4-6 s away
{"type":"turn","exchange":4,"heard":"I'd start with EXPLAIN ANALYZE…","action":"follow_up",
 "reply":"Could you walk me through…","questionIndex":1,"questionCount":7,"followUps":1}
<binary WAV> … <binary WAV>                   one per sentence of `reply`
{"type":"state","state":"listening"}         reply done, turn saved
```

**No speech** 🧪: non-speech tags such as `[BLANK_AUDIO]`, `[NOISE]` or `(music)` are removed from every transcript; if nothing is left, the server sends `thinking` and then `listening`, with no `turn`, audio or `error`. Nothing is saved and `exchange` does not change. Just go back to listening.
A `turn` frame is **not committed until `listening` follows it**. If an `error` frame comes instead (speech synthesis or the save failed after the decision), the turn was discarded: revert to the progress before it. A failure before the decision is just `thinking` then `error`.

**5. Turn failure** ✅ (confirmed in the gateway logs from a concurrent run; message text from the code)
```json
{"type":"error","message":"Sorry, something went wrong — could you repeat that?"}
```

### Does the server speak first?

**No.** ✅ After the ack the server sends nothing (nothing arrived within 5 s in the live test) until the candidate's first utterance is complete. That first utterance can be anything ("Hi, I'm ready to start."). The reply to it is the interviewer's greeting plus prepared question 1. The UI must prompt the user to speak first, for example with a "Say hello to begin" prompt.

### Failed turns and recovery

- If transcription, the turn decision, synthesis or the save fails, the server sends the **error text frame** above. **The socket stays open** and the turn is **not committed**: the interview stays on the same question, and the candidate's next utterance is taken as their answer to it.
- Recovery: show or speak "please repeat your answer" and keep streaming. No reconnect or control message is needed.
- Time to failure can be long. Whisper and Piper each have a 15 s response timeout, and the turn decision has a 20 s budget (model retries and rate-limit waits included). Observed: about 4 s with a rejected API key, about 15.4 s in a rate-limited run. For comparison, a successful reply's first audio arrives about 4.3 s (median) after the 1.5 s silence that ends the turn.
- **Repeated error frames.** When the LLM provider's quota is exhausted, *every* turn fails: one live run got 23 error frames over about 13 minutes before Groq accepted requests again (`voice-orchestrator/ARCHITECTURE.md`). Nothing was lost, and the interview continued afterwards. After a few consecutive errors, the UI should offer "try again later" instead of asking the user to repeat indefinitely. The socket can stay open, and reconnecting later resumes at the same question.
- Edge case (📖): if synthesis fails partway through a reply, the client may already have received some sentence frames **before** the error frame, and the turn is still not committed. The candidate then hears part of a reply followed by "could you repeat that?".

### Close codes

The gateway completes the WebSocket upgrade (HTTP 101) before contacting voice-orchestrator. So **rejections arrive as a close frame after the socket has opened, not as an HTTP error.** Handle them in `onclose` and read `code` and `reason`.

| Code | Reason | Trigger | Client action |
|---|---|---|---|
| 1000 ✅ | (empty) | The interviewer chose `end`: the closing remark was spoken, then the socket closed. The session goes to `/sessions` | Interview finished. Let the queued audio finish, then open the results page and poll `/sessions` |
| 1008 ✅ | `invalid token` | `token` missing, malformed or expired | Re-login |
| 1008 ✅ | `questionSetId required` | Param missing | Bug |
| 1008 ✅ | `questionSetId must be a UUID` | Param not a UUID | Bug |
| 1008 ✅ | `question set not found or not owned` | Unknown id, or another user's set | Show an error, go back to the question sets |
| 1009 ✅ | `Max frame length of 65536 has been exceeded.` | A client frame larger than 64 KB | Bug: send smaller frames |
| 1011 📖 | (empty) | Setup failed after the token check: question-service unreachable or erroring, Redis down, the token rejected by question-service, or an error while finishing an earlier ended interview's hand-off | Retry later |
| 1002 ✅ | `Protocol error` | The gateway's upstream handshake failed. Seen for a wrong path (`/voice/other`); 📖 probably also when voice-orchestrator is down | Retry later; if the path is right, treat it as service unavailable |
| 1006 | — | Network drop with no close frame (browser-generated). In a browser this is also what a handshake **429** (rate limit) or **403** (disallowed origin, §2) looks like | Reconnect to resume, **with backoff** |

### Handshake rate limit

The upgrade request goes through the same gateway rate limiter as REST: a bucket per user, burst 10, refilling at 5/s. Over the limit, the **handshake itself fails with HTTP 429** ✅: empty body, the `X-RateLimit-*` headers, `Access-Control-Allow-Origin` for an allowed origin, and no `Retry-After`. No socket is opened, and the voice service never sees the request.

Live: 20 simultaneous upgrades from one user gave 15 opened sockets (the burst of 10 plus refills while the connections were being set up) and 5 × 429. A second burst of 20 straight after got 20 × 429. One attempt 3 s later went through.

A browser cannot read that 429: it fires `onerror`, then `onclose` with **1006**, exactly like a network drop. So reconnect logic must **back off** (e.g. 1 s, 2 s, 4 s…), not retry in a tight loop, which would keep the bucket empty.

### Reconnects and resume

- The interview lives in Redis under (user, questionSetId) for **48 hours after its last committed turn** (the timer restarts on every turn). Reconnecting within that window with the same `token` user and `questionSetId` **resumes at the same question**. The ack's `sessionId` is the same as before.
- **On resume the server does not repeat the current question.** As on a fresh connect, it waits silently for the candidate to speak. The `progress` frame's `lastReply` 🧪 carries the pending question's text, so show it and prompt the user to answer.
- Closing the socket without an `end` decision does **not** create a history entry. After 48 h idle the interview is lost.
- After an interview has ended (code 1000), connecting again with the same `questionSetId` **starts a brand-new interview** from the greeting.

### What the WebSocket does *not* send

- **The prepared question's original wording.** The interviewer rephrases it; `reply` is what was actually said. The prepared questions are available from `GET /questions/{id}`, in the order `questionIndex` counts.
- **Live (partial) transcript while the candidate is still speaking.** `heard` arrives once per utterance, after it is complete.
- **Feedback or scores.** Those come only after the interview ends, from `GET /sessions/{id}`.

### Interview length

With `N` prepared questions, each question before the last gets up to 2 follow-ups. The last gets none: the answer to it always ends the interview (`end`), so there are at most `3N − 1` exchanges including the opener. A safety cap of `1 + 3N` exchanges also forces `end`. The model may end early when the candidate asks to stop, as in the live run.

---

## 10. Typical UI flow

1. `POST /auth/register` → `POST /auth/login` → store `token` and `expiresAt`.
2. `POST /jd` and `POST /resumes`.
3. `POST /compatibility/analyze` → poll `GET /compatibility/{id}` until `COMPLETED` or `FAILED` (minutes).
4. `POST /questions/generate` with `jdId` (+ `compatibilityAnalysisId` once `COMPLETED`) → seconds.
5. Open `ws://…/voice/session?token=…&questionSetId=…` → wait for `session` and `progress` (show "Question 1 of N", or `lastReply` on a resume) → stream 16 kHz mono s16le continuously → the user speaks first → on `thinking`, show a thinking indicator → on `turn`, show the caption, "we heard", and the new progress → play WAV frames as they arrive → on `listening`, back to "your turn" → on `error`, revert any uncommitted `turn` and ask the user to repeat → on close 1000, go to step 6.
6. Poll `GET /sessions` for the new entry → `GET /sessions/{id}` until `feedback` is non-null, giving up after about 90 s (§8).

---

## What could not be confirmed

1. **Gateway behaviour when a service is down** (502/503/504, its body, timeouts). Not tested, because stopping a container would have disrupted another interview running on the same stack.
2. ~~Whether the `/voice` upgrade gets HTTP 429 when rate-limited~~. Now confirmed live: it does (§9, Handshake rate limit).
3. **The failure close code 1011** for WebSocket setup errors (question-service down, Redis down). Read from code, not triggered.
4. **The `{"type":"error"}` frame from my own client.** Not triggered by me, for the same reason as item 1. It was confirmed only from voice-orchestrator logs of the concurrent harness run (`Turn processing failed …` at 15:14:15 and 15:15:01 UTC), and the frame text comes from the code. The `voice_interview_run.py fail` run recorded in `voice-orchestrator/ARCHITECTURE.md` (2026-11-29, bad API key) also confirms it end to end: fallback frame, no audio, socket stays open, turn not committed.
5. **Partial reply then error** (synthesis fails after some sentences were sent). Read from code only.
6. **Echo or queued audio during playback** becoming the next utterance. Inferred from the sequential (`concatMap`) handling, not tested.
7. **Browser clients.** All WebSocket tests used Python `websockets`, not a browser. Not checked: how a browser reports these close codes. The `Origin` handling on the upgrade (§2) was checked live with a non-browser client sending `Origin` headers.
8. **Idle timeouts** on an open WebSocket that sends nothing (gateway or Netty). Not measured.
9. **What Whisper returns for silence or noise-only utterances**, and whether an empty transcript produces a reply. Not tested.
10. **Server-side 500s**: question generation giving up (500), `FileStorageException` (500), LLM quota exhausted (503), Kafka publish failure (503). All read from code.
11. **The 401 caused by a service rejecting a forwarded token** on `/compatibility/analyze` and `/questions/generate`. From code only.
12. ~~The final state of `feedback` when generation fails on every retry~~. Now settled: it stays `null` permanently (§8), from the code and a live run recorded in `voice-orchestrator/ARCHITECTURE.md`.
13. **The `ABANDONED` session status**: it exists in the enum but nothing writes it (an abandoned interview just expires from Redis after 48 hours, with no history row); whether a future change will is unknown.
14. **Maximum lengths** for `rawText`, `role` and `company`. None are enforced by validation annotations; the database column limits were not checked.
15. **List ordering** for `GET /jd`, `/resumes`, `/questions` and `/sessions`. There is no `ORDER BY` in the controllers or services, so the order is unspecified.
16. **Analysis timing.** It depends on the machine and on where Ollama runs. The 2 min 36 s figure is from one run with host Ollama.
17. **Environment note.** At test time the stack's `.env` pointed compatibility-service at the host's Ollama (`OLLAMA_BASE_URL=http://host.docker.internal:11434`), which was not running, so the first analysis failed with the embedding error shown in §6. Host Ollama was started temporarily to capture the completed analysis and stopped afterwards. No code or config was changed.
18. **The text frames (`session` with `type`, `progress`, `state`, `turn`) in a live run.** Added after the capture; covered by `VoiceWebSocketHandlerFramesTest` through the real handler with stubbed whisper, Groq and Piper, not yet seen through the gateway.
