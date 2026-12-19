# 09 — AI Hints and Async Jobs

> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602`
> **Read this after:** [`08_CODE_EXECUTION_SANDBOX.md`](08_CODE_EXECUTION_SANDBOX.md)
> **Scope:** static code reading only. No Gemini call was made, no job was processed, and no failure injection was performed.

DevCast uses AI in two different ways:

1. **Async hint evaluation** after a final submission (BullMQ + worker inside the API process).
2. **Synchronous challenge authoring** when an instructor asks for starter code and test cases.

They share a Gemini client and fallback templates, but they have different reliability behavior.

---

## 1. The async hint path in one diagram

```text
┌──────────────┐
│ Browser      │
│ Submit       │
└──────┬───────┘
       │ POST /api/submissions
       ▼
┌──────────────────────────────────────────────┐
│ API server (:3000)                           │
│                                              │
│ 1. auth + rate limit (5 / 5 min)             │
│ 2. session must be ACTIVE                    │
│ 3. sandbox run (synchronous)                 │
│ 4. UPSERT submission                         │
│    status = EXECUTED | ERROR                 │
│ 5. enqueue "ai-evaluation" job (not awaited) │
│ 6. respond 202 { status: "evaluating" }      │
└──────┬───────────────────────────────────────┘
       │ BullMQ job in Redis
       ▼
┌──────────────────────────────────────────────┐
│ Same API process                             │
│ BullMQ Worker "ai-evaluation"                │
│ concurrency 2                                │
│                                              │
│ circuit breaker (3 failures / 30 s)          │
│        │                                     │
│        ├─ success → Gemini hint              │
│        └─ failure → static hint              │
│                                              │
│ UPDATE submission                            │
│   aiHint, aiScore, aiEvaluatedAt,            │
│   status = AI_EVALUATED                      │
│ publishToUser(userId, "hint_ready")          │
└──────┬───────────────────────────────────────┘
       │ Redis pub/sub → WS server
       ▼
┌──────────────┐
│ user:<id>    │
│ room only    │
└──────────────┘
```

**Important architectural fact:** the worker is started by `initAIWorker()` inside `api-server.ts`. There is no separate worker container. The API process both serves HTTP and consumes AI jobs.

---

## 2. Why a queue at all?

Gemini latency is unpredictable. If the submit route waited for Gemini:

- the HTTP request would stay open for seconds;
- a slow or failed model would block the viewer;
- retries would be tied to the browser connection.

The queue decouples grading from feedback:

```text
fast path: sandbox result returned in the 202 response
slow path: hint arrives later over WebSocket
```

The trade-off is that the client must handle "results now, hint later", and the server must handle jobs that fail or arrive after the user has gone offline.

---

## 3. Queue configuration

```ts
new Queue('ai-evaluation', {
  connection: <dedicated ioredis client>,
  defaultJobOptions: {
    attempts: 3,
    backoff: { type: 'exponential', delay: 2000 },
    removeOnComplete: 100,
    removeOnFail: 500
  }
})
```

| Setting | Meaning |
|---|---|
| `ai-evaluation` | Queue name. One queue for all hints. |
| `attempts: 3` | A failed job is retried up to three times total. |
| exponential backoff `2000` | Delays grow between attempts. |
| `removeOnComplete: 100` | Keep the last 100 completed jobs. |
| `removeOnFail: 500` | Keep the last 500 failed jobs. |
| `priority: 1` | Set per job in `enqueueAIEvaluation()`. Lower number = higher priority in BullMQ. |

The queue and worker use **two separate Redis connections** with `maxRetriesPerRequest: null`, as BullMQ requires. TLS is enabled when the URL starts with `rediss://`.

The general app Redis client (`lib/redis.ts`) is a third connection, and the Socket.IO adapter adds more. A single API + WS deployment therefore holds several Redis connections.

---

## 4. Job payload

`AIJobData` contains more than the hint prompt needs:

```json
{
  "submissionId": "uuid",
  "userId": "uuid",
  "streamId": "uuid",
  "challengeSessionId": "uuid",
  "code": "student code",
  "language": "python",
  "challenge": {
    "description": "problem statement",
    "testCases": [ { "input": "…", "expected_output": "…" } ],
    "staticHints": ["…", "…"]
  },
  "testResults": {
    "passed": 2,
    "total": 3,
    "cases": [
      { "input": "…", "passed": false, "actual": "…", "expected": "…" }
    ],
    "error": "optional"
  }
}
```

The job lives in Redis. With `removeOnComplete` / `removeOnFail`, recent job payloads — including student code and expected outputs — remain in Redis for a while. This is worth knowing for data-retention reviews.

---

## 5. Worker lifecycle

```text
API starts
  → initAIWorker()
      → create queue connection
      → create worker connection
      → create Queue("ai-evaluation")
      → create Worker("ai-evaluation", processor, { concurrency: 2 })
      → register "failed", "completed" handlers
  → API begins listening on :3000

API receives SIGTERM/SIGINT
  → closeAIWorker()
      → worker.close()
      → queue.close()
  → closeRedis()
  → prisma.$disconnect()
```

### What happens on a crash

BullMQ uses locks. If the API process dies mid-job, the job's lock expires and another worker can pick it up. In this repository there is only one API container in production, so recovery waits for the process to restart and the lock to expire.

### What happens when you scale the API

Each API replica calls `initAIWorker()`, so each replica runs a worker with concurrency 2. BullMQ distributes jobs across them. That scales AI throughput, but:

- the circuit breaker is **per process**, not shared;
- each replica consumes Redis connections;
- an API restart drops that replica's in-flight HTTP requests, though jobs are retried.

---

## 6. Hint generation

### 6.1 Prompt

`evaluateWithAI()` builds a prompt with:

- the challenge description;
- the student's code in a fenced block;
- the pass rate (`2/3 tests passed`);
- up to **two failing cases**, each with input, expected, and actual/error;
- any runtime error;
- a request for JSON `{ "hint": "...", "score": 0.0–1.0 }`.

Model settings:

```text
model:            config.geminiModel (default "gemini-3.6-flash")
systemInstruction: programming tutor; output ONLY valid JSON
maxOutputTokens:  200
temperature:      0.7
responseMimeType: application/json
```

The prompt explicitly asks for a hint that guides "without revealing the solution", but that is an instruction, not a guarantee.

### 6.2 Parsing

```text
result.response.text()
  → trim
  → strip leading ```lang fence and trailing ```
  → JSON.parse
  → hint = parsed.hint || fallback text
  → score = Number(parsed.score)
  → if score > 1: score = score / 100
  → clamp to 0..1
```

If parsing fails, the hint stays `"Try reviewing your logic carefully."` and the score becomes `0`.

### 6.3 Sanitization and validation

```text
sanitizeAIOutput(text):
  remove anything that looks like an HTML tag
  trim
  truncate to 500 characters

validateAIHint(hint, challenge):
  reject if length > 500
  reject if it contains ```
  reject if it contains any expected_output longer than 3 characters
```

If validation fails, the worker uses a static hint instead.

The expected-output check is a useful leak guard, but it is literal substring matching. A hint can still describe the answer in prose, and the AI is given the expected values for up to two failing cases in the first place.

### 6.4 Static fallback

```text
staticHints = challenge.staticHints || ["Try reviewing your logic carefully."]
pick one at random
qualityScore = 0.5
```

The seed gives every seeded challenge three static hints, so the fallback is meaningful even without a Gemini key.

---

## 7. Circuit breaker

```text
state: closed | open | half-open
threshold: 3 failures
cooldown: 30 seconds

call(fn, fallback):
  if open:
     if now - lastFailure > cooldown → half-open, try
     else → return fallback
  try:
     result = fn()
     reset failures, state = closed
     return result
  catch:
     failures++
     lastFailure = now
     if failures >= 3 → open
     return fallback
```

Important properties:

- It is **in-memory**, so it resets when the API restarts and is not shared across replicas.
- It wraps only hint evaluation, not test-case generation.
- It counts failures of the whole evaluation function, including JSON/parse errors that occur after a successful HTTP call? The `evaluateWithAI` function catches JSON parse errors internally, so those do not trip the breaker. Network/model errors do.
- A half-open trial that fails increments the existing failure count and reopens immediately.

---

## 8. Persisting and delivering the hint

After a hint is chosen (AI or static):

```text
prisma.submission.update({
  aiHint: hint.text,
  aiScore: hint.qualityScore,
  aiEvaluatedAt: new Date(),
  status: "AI_EVALUATED"
})

publishToUser(userId, "hint_ready", {
  submissionId,
  hint: hint.text,
  userId
})
```

### Delivery semantics

- `publishToUser` emits to `user:<userId>` through the Redis emitter.
- It does **not** persist a `StreamEvent` and does **not** include `streamId` or `seq`.
- If the viewer is offline, the event is lost, but the hint is in Postgres.
- A later `session_snapshot` includes `mySubmission.aiHint` if the challenge is still active and the user has a submission.
- If the user reloads after the challenge ended, the stream page will not show the old challenge, so the hint may no longer be visible in the UI even though it is stored.

### The client race

```text
Submit response sets mySubmission
        │
        ├─ if hint_ready arrives AFTER → reducer accepts it
        └─ if hint_ready arrives BEFORE → reducer sees mySubmission = null
                                        → ignores the hint permanently
```

The worker uses the static fallback instantly when there is no Gemini key, so this race is plausible in local development. There is no client-side retry or "fetch hint" endpoint.

---

## 9. Failure behavior

### 9.1 Enqueue failure

```text
enqueueAIEvaluation(...).catch(err => console.error(...))
```

The submit route does **not** await the enqueue and does **not** change the response. If Redis/queue is unavailable:

- the submission is saved with `status: EXECUTED`;
- the API still returns `202 { status: "evaluating" }`;
- no job exists, so no hint ever arrives;
- the submission stays `EXECUTED` forever (there is no reconciler).

This is a confirmed fire-and-forget gap.

### 9.2 Job failure

The worker registers:

```text
aiWorker.on('failed', async (job, err) => {
  write generic fallback hint
  aiScore = 0.5
  status = AI_EVALUATED
  publishToUser("hint_ready")
})
```

The handler does **not** inspect `job.attemptsMade`. BullMQ can emit failure events while retries remain, so a transient failure may write and send a fallback hint before a later retry succeeds. If that happens, the viewer can see the fallback and then a second hint, and the database ends with whichever write ran last.

Even if the event only fires on the final failure in your BullMQ version, the behavior is: generic hint, score `0.5`, status `AI_EVALUATED`. The submission never remains in a failed state for the UI.

### 9.3 No Gemini key

`getGenAI()` throws `"GEMINI_API_KEY not configured"`. The circuit breaker catches it, returns a static hint, and the job succeeds with status `AI_EVALUATED` and score `0.5`.

The API logs a warning at startup: `GEMINI_API_KEY not set — AI hints will use static fallbacks.`

### 9.4 Invalid model output

- Unparseable JSON → generic text, score 0.
- HTML/script content → stripped.
- More than 500 characters → truncated.
- Hint leaks an expected output → replaced by a static hint.

---

## 10. Test-case generation (a different, synchronous path)

`POST /api/challenges/generate-testcases` is used by the challenge creation UI.

```text
Instructor browser
   │ POST /api/challenges/generate-testcases
   │ { title, description, language, sampleInput?, sampleOutput? }
   ▼
API :3000
   ├─ authenticate
   ├─ requireRole(INSTRUCTOR)
   ├─ (no rate limit)
   ├─ no BullMQ job
   └─ await generateChallengeTestCases(...)
        │
        ├─ no API key → keyword-based template
        │
        └─ with API key:
             for model in [config model, gemini-2.5-flash, gemini-2.0-flash]:
                generateContent (12s timeout race)
                maxOutputTokens 3500, temperature 0.2, JSON
                cleanAndParseJSON()
                if testCases non-empty → return
             → fallback template
```

### 10.1 Prompt

The prompt asks for:

- a **skeleton** starter code with a TODO and a dummy return;
- a complete standard-I/O driver;
- 3–5 test cases covering typical, boundary, and edge cases;
- exact JSON `{ starterCode, testCases[] }`.

The JavaScript driver instruction says to use `fs.readFileSync(0)`, which conflicts with the API preflight. Generated JavaScript starters can be rejected before execution.

### 10.2 Fallback templates

Without a key, or if all models fail, `generateFallbackChallengeData()` chooses by keywords in the title/input:

| Keyword | Template |
|---|---|
| `two sum`, `pair sum` | Two Sum |
| `palindrome` | Palindrome check |
| `reverse` | Reverse string |
| `max subarray`, `maximum subarray`, `kadane` | Kadane |
| `array`, `index`, `digit`, `sum`, `nums` | Generic array/index problem |
| anything else | Generic stdin/stdout echo-like template |

These are **canned problems**, not generated from the instructor's actual description. A title like "Flatten a nested array" would not match a specific branch and would fall through to the generic template.

### 10.3 Reliability differences

| Property | Hint worker | Test-case generation |
|---|---|---|
| Runs in background | yes | no, blocks the HTTP request |
| Retries | 3 | none |
| Circuit breaker | yes | no |
| Per-model timeout | one overall call | 12 s per candidate |
| Fallback | static hints | canned templates |
| Rate limit | none for hints; submit limit applies | none |
| Job persistence | Redis | none |

Worst case, an instructor request can wait for three models × 12 seconds plus parsing, with no streaming or progress indicator beyond the UI's loading state.

---

## 11. Privacy and prompt-injection notes

- Student code, challenge descriptions, and up to two failing expected outputs are sent to Google's Gemini API.
- The job payload also stores all test cases in Redis.
- Display names and emails are **not** included in the hint prompt.
- Student code is inserted directly into the prompt. A student can write comments or strings that try to instruct the model. The system instruction says to behave as a tutor, but there is no structural separation between instructions and untrusted code.
- Output is sanitized for HTML and length, not for misleading content.
- There is no token/cost accounting per user or per stream.
- `hintRateLimit` is defined as 3 per hour but is **not attached to any route**, so it enforces nothing.

---

## 12. Failure modes

| Symptom | Likely cause | Evidence |
|---|---|---|
| Submit returns `202 evaluating`, no hint ever | Enqueue failed (Redis/queue down) | `.catch` only logs |
| Static hint appears even with a valid key | Circuit breaker open or validation rejected output | Worker logs |
| Two hints for one submission | Retry/failure handler interaction | `failed` handler ignores `attemptsMade` |
| Hint appears after a page refresh but not live | Race with `mySubmission` or socket not in `user:<id>` | Client reducer |
| Hint is generic every time | No `GEMINI_API_KEY` | Startup warning |
| Generation request takes ~36 s then returns canned data | Three model attempts timed out | 12 s race × 3 |
| JS starter rejected by preflight | Template uses `require('fs')` | AI template + API preflight |
| Seeded challenges have meaningless tests | Seed uses `case_1` / `expected_1` placeholders | `prisma/seed.ts` |
| AI job runs twice after restart | BullMQ lock expiry and retry | Queue semantics |

---

## 13. Common confusions

### "Is there a separate AI worker service?"

No. `initAIWorker()` runs inside `api-server.ts`. There is no worker container in either Compose file.

### "Does the submit response contain the hint?"

No. It contains test results and `status: "evaluating"`. The hint arrives later over the `user:<id>` room, or in a later snapshot.

### "Is the hint broadcast to the class?"

No. It is 1:1 to the submitting user.

### "Does a failed AI job leave the submission stuck?"

Usually not in the UI: the `failed` handler writes a generic hint and marks it `AI_EVALUATED`. The exception is enqueue failure, which leaves the submission at `EXECUTED` with no hint.

### "Does the AI see hidden tests?"

There are no hidden tests. It sees up to two failing cases plus the full test list in the job payload.

### "Is test-case generation queued?"

No. It is a synchronous HTTP request and can take tens of seconds.

### "Does the circuit breaker protect test-case generation?"

No. Only hint evaluation uses it.

### "Is the AI rate-limited?"

Hints are indirectly limited by the submit limit (5 per 5 minutes per user/session). The dedicated `hintRateLimit` exists but is unused. Test-case generation has no limit.

### "Are AI hints guaranteed to be correct?"

No. They are model output with basic sanitization and a literal expected-output check. Treat them as suggestions.

---

## 14. Key takeaways

1. AI hints are asynchronous; test-case generation is synchronous.
2. The BullMQ worker runs inside the API process with concurrency 2.
3. Jobs retry three times with exponential backoff and are retained in Redis.
4. Gemini output is parsed as JSON, normalized to a 0–1 score, sanitized, and checked for literal answer leaks.
5. A per-process circuit breaker falls back to static hints after three failures.
6. `hint_ready` is delivered only to `user:<id>` and is not persisted as an event.
7. Enqueue failures are silent; the submission can remain `EXECUTED` with no hint.
8. The `failed` handler does not distinguish retries, which can produce multiple hints.
9. Test-case generation has no retries, no queue, and no rate limit; it falls back to canned templates.
10. Student code and test data are sent to an external AI provider.

---

## 15. Hinglish recap

Submit karte hi API pehle sandbox se test results nikalta hai, submission save karta hai, aur background me BullMQ queue `ai-evaluation` me ek job daal deta hai. Wahi API process worker bhi chalata hai (concurrency 2). Worker Gemini se hint maangta hai; fail hone par circuit breaker static hint de deta hai. Hint submission row me save hota hai aur sirf usi user ke `user:<id>` room me `hint_ready` ke roop me bhejta hai. Agar Redis ya queue down ho to enqueue fail chup-chaap log hota hai aur hint kabhi nahi aata. Test-case generation alag hai — instructor ki request synchronous rehti hai, model fail hone par keyword-based canned template milta hai. AI ko student code aur test data bheja jata hai, isliye privacy aur prompt injection ka dhyan rakhna chahiye.

---

## 16. Sources

- [`server/src/services/ai-worker.ts`](../../server/src/services/ai-worker.ts)
- [`server/src/api-server.ts`](../../server/src/api-server.ts)
- [`server/src/routes/submissions.ts`](../../server/src/routes/submissions.ts)
- [`server/src/routes/challenges.ts`](../../server/src/routes/challenges.ts)
- [`server/src/lib/socket.ts`](../../server/src/lib/socket.ts)
- [`server/src/middleware/rateLimit.ts`](../../server/src/middleware/rateLimit.ts)
- [`server/src/config.ts`](../../server/src/config.ts)
- [`client/src/hooks/useStreamState.ts`](../../client/src/hooks/useStreamState.ts)
- [`client/src/components/ResultsPanel.tsx`](../../client/src/components/ResultsPanel.tsx)
- [`server/prisma/seed.ts`](../../server/prisma/seed.ts)

---

**Previous:** [`08_CODE_EXECUTION_SANDBOX.md`](08_CODE_EXECUTION_SANDBOX.md) · **Next:** [`10_FRONTEND_AND_UI.md`](10_FRONTEND_AND_UI.md)
