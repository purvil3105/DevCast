# 12 — Limitations, Risks, and Interview Guide

> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602` (2026-10-16)
> **Guide written:** 2026-10-25
> **Read this after:** [`07_REALTIME_LAYER.md`](07_REALTIME_LAYER.md), [`08_CODE_EXECUTION_SANDBOX.md`](08_CODE_EXECUTION_SANDBOX.md), [`09_AI_AND_ASYNC_JOBS.md`](09_AI_AND_ASYNC_JOBS.md)
> **Scope:** static reading of source, configuration, schema, Docker files, and CI. No application was started, no exploit was attempted, no load test was run, and no production deployment was performed.

This is the honest file. It separates three things that are easy to mix up:

1. **What the code actually does.**
2. **What the README claims.**
3. **What nobody has verified yet.**

The goal is not to make DevCast look bad. The goal is to make you sound accurate in an interview, and to show you where a real fix would start.

---

## 1. Three labels to use in every discussion

| Label | Meaning | Example |
|---|---|---|
| **Verified** | Seen directly in tracked code or config | "The API listens on `3000`; Socket.IO listens on `3001`." |
| **Unverified** | Plausible, but not measured or executed in this review | "The README says ~2.5–3.5 s latency; no benchmark exists in the repo." |
| **Gap** | The code clearly does not do what the product implies | "Live viewers do not receive `solution_reveal` until they reconnect." |

Use these words out loud. Interviewers notice the difference between "it is secure" and "the design has these controls, but I have not tested them."

### 1.1 The trap to avoid

Do **not** say:

> "It uses Docker, so the sandbox is secure."

Say:

> "It runs untrusted code in sibling Docker containers with `--network none`, memory and CPU caps, and some hardening flags. The sandbox service itself mounts the host Docker socket, and several execution paths omit the strongest flags. I would treat it as an MVP boundary, not a hardened multi-tenant sandbox."

That answer is longer, but it is true and it shows judgment.

---

## 2. Honest scorecard

| Area | What exists | What is missing or weak | Confidence |
|---|---|---|---|
| **Auth** | bcrypt hashes, 15-minute access JWT, 7-day refresh token with Redis `jti` allowlist, rotation on refresh, role checks | Client logout does not call the server; tokens live in `localStorage`; no login/register rate limit; no email verification or password reset; no auth tests | High |
| **Live video** | RTMP ingest, native HLS, `on_publish` / `on_publish_done` callbacks, 1 s fragments, 4 s playlist | No adaptive bitrate, no DRM, no latency measurement, no CDN, single Nginx node | High |
| **Realtime** | Socket.IO, Redis adapter + emitter, rooms, snapshot, 100-event replay, reconnect handling | No event schema validation, no per-event rate limit, stale snapshot sequence, full replay instead of gap replay, one missing client listener | High |
| **Sandbox** | Separate HTTP service, Docker CLI, sibling containers, preflight regex, timeouts, memory/CPU flags | Host Docker socket, unauthenticated `/execute`, inconsistent hardening, ignored memory limit, no queue/concurrency cap, no hidden tests | High |
| **AI** | BullMQ queue, in-process worker, Gemini call, 3 attempts, circuit breaker, static fallback, 1:1 hint delivery | Worker dies with the API, no cost/quota control, job payload contains student code + test cases, hint rate limiter is unused | High |
| **Data** | 8 Prisma models, Postgres, Redis keys, Cloudinary/local thumbnails | `db push` instead of migrations, dead `LeaderboardEntry`, no unique event sequence, no retention, no delete endpoints | High |
| **Frontend** | React 19, Vite, Monaco, HLS.js, route guard, reducer, reconnect UI | No frontend tests, some placeholder UI, VOD replay incomplete, no accessibility audit | Medium |
| **Ops** | Docker Compose dev/prod, Caddy TLS, health checks, bind mounts | No metrics/tracing, no backups, no HA, no autoscaling, no log aggregation | Medium |
| **Quality** | TypeScript, Prisma generate, CI build | No test files; CI only type-checks server/sandbox and builds the client; no lint step | High |

**One-line summary:** a coherent MVP with good separation of concerns and several sharp edges that are visible in the code.

---

## 3. Confirmed gaps, ranked by severity

Severity here means **impact if this were exposed to real users**, not how hard it is to fix.

| ID | Severity | Area | Finding |
|---|---|---|---|
| G1 | **High** | Sandbox | Host Docker socket + unauthenticated `/execute` + inconsistent container hardening |
| G2 | **High** | Grading | Full test cases, including `expected_output`, are sent to every viewer |
| G3 | **High** | Auth | Client logout does not call the server; refresh token stays valid |
| G4 | **Medium** | Realtime | `solution_reveal` is published but not listened for by connected clients |
| G5 | **Medium** | API | `POST /api/streams/:id/reaction` silently does nothing in the API process |
| G6 | **Medium** | VOD | Dev VOD hook points at a script the dev image does not contain; client loads only 200 events; replay drops `mySubmission` |
| G7 | **Medium** | Developer UX | Dev Compose reseeds the database on every API start; Linux RTMP callback uses an unresolvable hostname |
| G8 | **Medium** | Grading | TypeScript is advertised but unsupported; unknown languages fail silently; comparison is string-based; memory limit is ignored |
| G9 | **Medium** | Abuse control | Fixed-window rate limiting, fail-open on Redis errors, no login/WS limits, unused hint limiter |
| G10 | **Medium** | Quality | No automated tests; CI cannot catch the bugs above |
| G11 | **Low–Medium** | Data/Ops | `db push`, dead schema, stale `session.seq`, no retention/backups/observability |

The next sections explain each one with evidence and a fix.

### G1 — The sandbox is a Docker-socket service, not a strong multi-tenant boundary

**What the code does**

- `sandbox` is a separate Express service exposing `POST /execute` and `GET /health` ([`sandbox/src/index.ts`](../../sandbox/src/index.ts)).
- The endpoint has **no authentication middleware**. In development, Compose publishes it on host port `4000`; in production it is only on the internal network ([`docker-compose.yml`](../../docker-compose.yml), [`docker-compose.prod.yml`](../../docker-compose.prod.yml)).
- The service container mounts `/var/run/docker.sock` so it can start sibling containers:
  ```yaml
  volumes:
    - /var/run/docker.sock:/var/run/docker.sock
  ```
- It shells out to the Docker CLI (`docker run ...`), not a per-submission microVM ([`sandbox/src/runner.ts`](../../sandbox/src/runner.ts)).
- The strongest path uses:
  ```text
  --network none
  --memory 128m  --cpus 1
  --read-only  --cap-drop=ALL  --security-opt=no-new-privileges
  -v <tmp>:/app:ro
  ```
- But the compile step and the "CP-style" branches use only `--network none --memory ... --cpus 1 -v ...`, without `--read-only`, `--cap-drop=ALL`, or `no-new-privileges`.
- No `--user` is set, so official images run as their default user (root in `gcc`, `python:alpine`, and `node:alpine`).
- There is no `--pids-limit`, no explicit seccomp profile, and no image pre-pull. A cold submission may wait for a Docker image pull.
- `memoryLimitMb` is accepted by `/execute` and sent by the API, but `runCode()` never receives it; it hardcodes `256m` for compilation and `128m` for runs.

**Why it matters**

A container with the Docker socket can control the host Docker daemon. That is effectively root-equivalent control of the host. If an attacker can reach `/execute`, they can also make the service start arbitrary containers within the fixed `docker run` shape, consume CPU/memory/disk, and exploit any weakness in the container runtime or image.

This is not a claim that a specific escape works. It is a statement about the trust boundary: **the sandbox service is inside the trusted zone even though it executes untrusted input.**

**What to say in an interview**

> "The application-level isolation is reasonable for a demo: no network in the child, memory/CPU caps, read-only volume, cap drop on the main branch. The architectural weakness is that the sandbox container has the host Docker socket and `/execute` has no auth. A real deployment needs a rootless, socket-less runner, or a microVM/gVisor boundary, plus a queue and per-user quotas."

**Fix order**

1. Remove the public port and require an internal shared secret or mTLS on `/execute`.
2. Move execution off the Docker socket: rootless Podman, a dedicated runner node, gVisor, or Firecracker.
3. Apply one hardened `docker run` policy to **all** branches, including compile and CP-style.
4. Run as a non-root UID, add `--pids-limit`, `--ulimit`, `--tmpfs`, and a seccomp profile.
5. Pre-pull language images; add a queue with a global concurrency cap.
6. Honour `memory_limit_mb` from the challenge, with a safe upper bound.

---

### G2 — Test cases are not hidden

**What the code does**

The REST list endpoint does the right thing: for non-owners it strips `input` and `expected_output` and keeps only descriptions ([`server/src/routes/challenges.ts`](../../server/src/routes/challenges.ts)).

But the live path does not:

```ts
const sampleTestCases = Array.isArray(challengeConfig?.test_cases)
  ? challengeConfig.test_cases
  : [];

await publishStreamEvent(streamId, 'challenge_start', {
  challenge: { /* ... */ sampleTestCases },
});
```

The same full array is included in `session_snapshot` ([`server/src/lib/socket.ts`](../../server/src/lib/socket.ts)).

**Why it matters**

Every viewer receives the expected outputs in the `challenge_start` event and can read them in DevTools. The grading is no longer a test of problem solving; it is a test of reading a WebSocket frame. This also makes the REST sanitization misleading: one path protects the answers, the live path publishes them.

**Fix**

- Store two arrays: `sample_test_cases` (safe to show) and `private_test_cases` (never serialized to clients).
- Send only sample inputs or descriptions to clients.
- Grade with private tests in the sandbox; return only pass/fail counts and safe error messages.

---

### G3 — Logout does not revoke the refresh token

**What the code does**

Server-side, `POST /api/auth/logout` exists and revokes the token:

```ts
const decoded = jwt.verify(refreshToken, config.jwtSecret);
if (decoded.jti) await redis.del(`refresh:${decoded.userId}:${decoded.jti}`);
```

Client-side, `logout()` only removes three keys from `localStorage`. No request is sent to the server.

**Why it matters**

- The access token remains valid until it expires (default `15m`).
- The refresh token remains valid in Redis for up to 7 days if it was copied before logout.

**Fix**

- Call `POST /api/auth/logout` with the refresh token before clearing storage.
- Consider a short-lived access-token denylist if immediate access revocation is required.

---

### G4 — Live solution reveal is missing one listener

**What the code does**

The server publishes and persists the event, and the client reducer supports it. But `useSocket` subscribes to a fixed list of event types, and `solution_reveal` is **not in the list**.

**What the user sees**

- A viewer already connected when the instructor clicks "reveal" does **not** see the solution.
- A viewer who joins later, reloads, or reconnects **does** see it, because `session_snapshot` includes `solutionCode`.

**Fix**

Add `'solution_reveal'` to `eventTypes`, then add a socket-level test.

---

### G5 — The REST reaction endpoint is a silent no-op

**What the code does**

`POST /api/streams/:streamId/reaction` imports `getIO()` and emits to the room. `getIO()` throws when Socket.IO has not been initialized; the API process never initializes it. The `catch` swallows the error and the route still returns `{ success: true }`.

**Why it matters**

- The API contract is false.
- The real UI uses the Socket.IO `send_reaction` event, so reactions work in the browser, but the REST endpoint is dead.

**Fix**

- Delete the REST route, or implement it with the Redis emitter.

---

### G6 — VOD and replay are incomplete

There are three separate issues.

#### 6.1 Dev VOD hook points at a missing script

The development Nginx config calls:

```nginx
exec_record_done bash /etc/nginx/s3_upload.sh $path $name;
```

But the media-server Dockerfile copies only `vod_process.sh`. The dev VOD callback therefore does not run as configured.

#### 6.2 The client loads only the first 200 events

The API supports pagination, but the client calls it with no parameters.

#### 6.3 Replay does not restore the viewer's submission

`RESET_AND_REPLAY` rebuilds challenge, chat, and solution state, but sets `mySubmission = null` and never reconstructs it.

---

### G7 — Development environment traps

#### 7.1 The API container reseeds on every start

[`docker-compose.yml`](../../docker-compose.yml) runs:

```text
npx prisma db push && npm run db:seed && npm run start:api
```

`seed.ts` deletes users, courses, streams, challenges, submissions, and events before inserting demo data. Every API restart wipes local data.

#### 7.2 RTMP callbacks use `host.docker.internal`

The dev Nginx config calls `host.docker.internal:3000`. `host.docker.internal` works on Docker Desktop, not by default on a Linux Docker host, and the dev Compose file has no `extra_hosts` entry.

---

### G8 — Language and grading mismatches

#### 8.1 TypeScript is advertised but not executable

The runner supports only `cpp`, `python`, and `javascript`. There is no branch for `typescript`, so TypeScript challenges fail silently with empty output.

#### 8.2 The server preflight blocks legitimate JavaScript

The API preflight rejects `require('fs')`, which conflicts with CP-style JavaScript templates that use `readFileSync(0)`.

#### 8.3 Comparison is string-based in both directions

The runner compares normalized strings, which can cause false positives (e.g., `1 2` vs `12`) and false negatives (JSON key order).

#### 8.4 The memory limit is accepted but ignored

The API sends `memoryLimitMb`, but the runner hardcodes memory limits.

---

### G9 — Rate limiting is approximate

| Limiter | Limit | Window | Notes |
|---|---|---|---|
| Submission | 5 | 300 s | Per user + challenge session |
| Run (no save) | 20 | 300 s | Separate budget |
| Hint | 3 | 3600 s | Defined but not attached to any route |
| Challenge trigger | 1 | 60 s | Per stream |

Implementation details:

- Fixed window: `INCR` + `EXPIRE`. A client can burst up to ~2x the limit across a window boundary.
- If Redis throws, the middleware calls `next()` and **fails open**.
- No limiter on `/api/auth/login` or `/api/auth/register`.
- No server-side limiter on Socket.IO events such as `send_reaction`.

---

### G10 — No automated tests, and CI cannot catch these bugs

There are no `*.test.ts`, `*.spec.ts`, or equivalent files. CI does:

1. `npm ci`
2. `npm run db:generate -w server`
3. `npx tsc --noEmit` in `server`
4. `npx tsc --noEmit` in `sandbox`
5. `npm run build -w client`

No test step and no lint step.

---

### G11 — Data and operational hygiene

- No migrations. Both environments use `prisma db push`; `server/prisma/migrations/` is absent.
- Dead schema. `LeaderboardEntry` is defined but never read or written.
- Stale `session.seq`. Go Live sets it to `"0"` and nothing updates it.
- No unique `(streamId, seq)`. A duplicate publish can create duplicate sequence numbers.
- No transaction around publish. `INCR` → Postgres insert → Redis ZADD → emit.
- No TTL on stream counters/replay. `stream:<id>:seq` and `stream:<id>:events` survive stream end.
- No retention for HLS/VOD/FLV. Disk grows until an operator cleans it.
- No delete endpoints. Users, courses, streams, challenges, sessions, and submissions are never deleted through the API.
- No metrics/tracing. `server/src` and `sandbox/src` contain `console` logging but no Prometheus, OpenTelemetry, Sentry, Pino, or Winston integration.

---

## 4. What is *not* verified

This table is intentionally blunt. Use it when an interviewer asks "how do you know?"

| Claim | Status in this review | What would prove it |
|---|---|---|
| "~2.5–3.5 s glass-to-glass latency" | README claim; no benchmark in the repo | Measure OBS capture → browser paint with a timer/network capture |
| "The sandbox is isolated" | Design read; no exploit test | Threat model + container escape testing + runtime policy audit |
| "It scales to many viewers" | Not tested | Load test with k6/Artillery; measure API, WS, Redis, and HLS at 1k/10k viewers |
| "VOD works" | Code read; not executed | Run a real OBS broadcast, wait for `exec_record_done`, verify `vodUrl` and playback |
| "AI hints work" | Code path read; no Gemini call | Submit a failing solution with a real key; verify `hint_ready` and DB update |
| "TypeScript is supported" | Editor support only; runner has no branch | Add a TS challenge, run it, observe failure |
| "Production deployment works" | Compose/Caddy read; not deployed | Deploy to a clean VM, run health checks, restart, restore from backup |
| "The UI is accessible" | Not audited | Keyboard/screen-reader audit, axe, contrast checks |
| "The database is durable" | Bind mounts read; no backup test | Restore drill from a real backup |
| "The tests pass" | No tests exist | Add and run them |

**Do not fill these blanks with confidence.** The correct interview answer is: "I read the code; I did not run a load test or a penetration test."

---

## 5. If you had one week

### P0 — before showing it to real users (1–2 days)

| Change | Why | Effort |
|---|---|---|
| Remove `expected_output` from `challenge_start` and `session_snapshot` | Grading integrity | Small |
| Authenticate `/execute`; stop publishing `4000` | Sandbox abuse | Small |
| Remove the Docker socket from the app-facing sandbox, or isolate the runner | Host compromise | Large |
| Apply one hardened `docker run` policy to every branch | Consistency | Small–Medium |
| Call `/auth/logout` from the client; revoke the refresh token | Session security | Small |
| Add `solution_reveal` to `useSocket` | Visible correctness | One line + test |

### P1 — within the week

| Change | Why | Effort |
|---|---|---|
| Fix dev VOD script copy and Linux `extra_hosts` | Local development actually works | Small |
| Paginate VOD events; restore `mySubmission` | Replay correctness | Medium |
| Reject unsupported languages; add TypeScript or remove the claim | Honest product | Medium |
| Typed output comparison | Correct grading | Medium |
| Add login/register/WS rate limits; use sliding window for auth | Abuse resistance | Medium |
| Add API + socket + reducer tests; wire CI | Prevent regressions | Medium–Large |

### P2 — before calling it production-ready

| Change | Why | Effort |
|---|---|---|
| Replace `db push` with reviewed migrations | Safe deploys | Medium |
| Add metrics, tracing, structured logs, alerts | Operability | Medium |
| Backups + restore drill | Durability | Medium |
| Retention jobs for HLS/VOD/FLV and Redis keys | Cost control | Medium |
| Move AI worker to its own process/service | API restarts should not stop hints | Medium |
| CDN for HLS; object storage for VOD | Scale and cost | Large |
| Rootless/microVM sandbox with a queue and quotas | Real multi-tenant safety | Large |

**If you can only do one thing:** stop leaking test answers, then fix the sandbox boundary.

---

## 6. Interview Q&A

### Q1. "Walk me through DevCast."

**Answer:**

> "It is a live coding classroom. An instructor streams from OBS over RTMP to Nginx, which produces 1-second HLS fragments. Viewers watch HLS in a React app with a Monaco editor. A REST API on `3000` handles auth, streams, challenges, submissions, uploads, leaderboards, and studio data. A separate Socket.IO process on `3001` handles rooms, chat, viewer counts, challenge events, and reactions. Both share Postgres for durable data and Redis for live state, pub/sub, replay, rate limits, and the BullMQ queue. A sandbox service on `4000` runs code in Docker containers. A BullMQ worker inside the API process calls Gemini for hints. Caddy terminates TLS in production and routes `/api`, `/socket.io`, `/hls`, `/vod`, and the SPA."

**Follow-up trap:** "Why two backend processes?" See Q2.

---

### Q2. "Why are the API and WebSocket servers separate?"

**Answer:**

> "They have different runtime profiles. REST requests are short and stateless; WebSocket connections are long-lived and stateful. Separating them means a deploy or crash of the API does not necessarily drop every socket, and each can scale independently. The cost is operational complexity: two containers, two configs, and a rule that cross-process communication must go through Redis. The reaction route is a good example of getting that rule wrong: it calls `getIO()` in the API process, where Socket.IO was never initialized, so it silently does nothing."

**Follow-up trap:** "Then how does the API broadcast?" Answer: `publishStreamEvent()` uses a Redis emitter, not a local `io` instance.

---

### Q3. "Why Redis? Why not just Postgres?"

**Answer:**

> "Postgres is the source of truth for accounts, courses, streams, events, challenges, sessions, and submissions. Redis holds the things that are hot, short-lived, or shared across processes: the `session:<streamId>` hash, the per-stream event counter and 100-event replay ZSET, refresh-token allowlists, rate-limit counters, the Socket.IO adapter/emitter channels, and BullMQ. Putting viewer counts or replay buffers in Postgres would add write load and latency for data that does not need durable storage."

**Follow-up trap:** "What happens if Redis dies?" Answer: live session state, replay, rate limits, refresh allowlists, and queued AI jobs are lost or degraded; accounts and submissions survive. Rate limiting fails open.

---

### Q4. "How does a challenge reach every viewer?"

**Answer:**

> "The instructor calls `POST /api/challenges/:streamId/trigger`. The route checks that the stream is live and the caller owns it, closes any old ACTIVE session, inserts a new `ChallengeSession`, writes `current_challenge_session_id` and `challenge_started_at` to the Redis session hash, and calls `publishStreamEvent('challenge_start', ...)`. That function increments `stream:<id>:seq`, inserts a `StreamEvent` row, adds the event to the Redis ZSET, and emits to the `stream:<id>` room through the Redis emitter. The WS process delivers it to sockets; the React reducer sets `currentChallenge` and starts the countdown."

**Follow-up trap:** "What is wrong with that path?" Answer: it sends full `test_cases` with `expected_output` to every viewer, and the trigger has no database-level guarantee of one ACTIVE session per stream.

---

### Q5. "How does reconnect work?"

**Answer:**

> "On connect, the server joins the socket to `stream:<id>` and `user:<id>`, increments the viewer count, sends `session_snapshot`, then sends `event_replay` with the last ~100 events from Redis. On reconnect, the client emits `reconnect_request` and gets the same snapshot and replay. The snapshot includes the current challenge, `mySubmission`, HLS URL, viewer count, and `solutionCode`."

**Follow-up trap:** "Is it gap-based?" Answer: no. The client sends no useful `lastSeq`; `session.seq` is never updated from `0`; the server always sends the full recent buffer. It works for a demo, but it can duplicate chat and does not guarantee exactly-once delivery.

---

### Q6. "How do you execute untrusted code?"

**Answer:**

> "The API applies a fast regex preflight, then calls the sandbox over HTTP with code, language, test cases, and limits. The sandbox applies its own preflight, writes the code to a temp directory, and runs Docker containers per test case. It uses `--network none`, memory/CPU caps, a read-only volume, and on the main path `--read-only`, `--cap-drop=ALL`, and `no-new-privileges`. It compares stdout or JSON output to the expected value and returns per-case results."

**Follow-up trap:** "What is the real security boundary?" Answer: the container runtime and the host Docker socket. The regex is not the boundary.

---

### Q7. "What are the sandbox's weaknesses?"

**Answer:**

> "Four things. First, the sandbox container mounts the host Docker socket, so compromising the sandbox service is close to compromising the host. Second, `/execute` has no authentication, and dev publishes it on `4000`. Third, hardening is inconsistent: compile and CP-style branches omit read-only/cap-drop/no-new-privileges, and containers run as root by default. Fourth, there is no queue or global concurrency cap, so many submissions can spawn many containers. Memory limits from the challenge are also ignored; the runner hardcodes them."

**Follow-up trap:** "How would you fix it?" Answer: rootless/socketless runner or microVM, authenticated internal API, one hardened policy for all branches, non-root user, pids/ulimit, pre-pulled images, queue with quotas, and real memory enforcement.

---

### Q8. "How do you stop students from seeing the answers?"

**Answer:**

> "Right now, we don't. The REST list endpoint sanitizes test cases for non-owners, but `challenge_start` and `session_snapshot` send the full array, including `expected_output`, to every viewer. The fix is to split public samples from private tests, send only sample inputs or descriptions to clients, and run the private tests server-side. The sandbox should return pass/fail counts and safe error messages, never the hidden expected values."

**Follow-up trap:** "What about the leaderboard?" Answer: it is computed from submissions at read time; there is no materialized leaderboard and `LeaderboardEntry` is unused.

---

### Q9. "Why BullMQ? Why is the worker inside the API?"

**Answer:**

> "Hints are slow and failure-prone, so they should not block the submission response. The API saves the submission, enqueues a job, and returns. BullMQ gives retries with exponential backoff (3 attempts) and keeps completed/failed jobs for inspection. The worker calls Gemini with a circuit breaker: after 3 failures it opens for 30 seconds and uses a static fallback. The trade-off is that the worker runs in the API process, so an API restart stops hint processing. Moving it to its own service is the obvious next step."

**Follow-up trap:** "What is in the job payload?" Answer: student code and test cases.

---

### Q10. "How is authentication secured?"

**Answer:**

> "Passwords are bcrypt-hashed. Login issues a 15-minute access JWT and a 7-day refresh JWT with a `jti`. The `jti` is stored in Redis under `refresh:<userId>:<jti>`, so refresh tokens can be rotated and revoked. Refresh verifies the token, checks the allowlist, deletes the old `jti`, and issues a new pair. Middleware verifies the access token and enforces roles for instructor-only routes."

**Follow-up trap:** "What is missing?" Answer: the client logout only clears storage and never calls the revoke endpoint; tokens in `localStorage` are exposed to XSS; there is no login/register rate limit; no email verification or password reset; no auth tests.

---

### Q11. "How would you scale this to 10,000 viewers?"

**Answer:**

> "Video first: HLS is already file-based, so put a CDN in front of `/hls` and `/vod`, and move recordings to object storage. For realtime, make the WS tier stateless with the Redis adapter, use WebSocket-only transport behind a load balancer, keep the API stateless and scale it behind the load balancer. Move the AI worker out of the API into its own pool. Add Postgres indexes, a read replica for leaderboards/studio, and Redis sizing for pub/sub and queues. Add per-user and per-IP rate limits, and load-test the whole path."

**Follow-up trap:** "What breaks first?" Answer: likely the single Redis/Postgres instance, HLS egress without a CDN, or the sandbox's Docker-per-test model.

---

### Q12. "What would you change first?"

**Answer:**

> "Stop leaking test answers, then harden the sandbox boundary, then fix logout, then add the missing `solution_reveal` listener. The first two are integrity and safety; the last two are small correctness fixes. After that, tests and migrations."

**Follow-up trap:** "Why not rewrite it?" Answer: the separation of concerns is sound.

---

### Q13. "Tell me about a bug you found by reading the code."

Use one of these.

**Option A — the silent reaction route:**

> "`POST /api/streams/:id/reaction` imports `getIO()` and catches every error. `getIO()` is only initialized in `ws-server.ts`, so in the API process it always throws, and the route still returns `{ success: true }`. The UI happens to use the Socket.IO `send_reaction` event instead, so the feature works in the browser while the REST endpoint is a no-op."

**Option B — the missing listener:**

> "The server publishes and persists `solution_reveal`, and the reducer handles it, but `useSocket` never subscribes to it. Already-connected viewers don't see the solution; a reload or reconnect does, because the snapshot includes `solutionCode`."

**Option C — the dev VOD script:**

> "The dev Nginx config calls `/etc/nginx/s3_upload.sh`, but the dev Dockerfile only copies `vod_process.sh`. The hook points at a missing file, so dev VOD never runs as configured. Production uses a different config and the correct script."

---

### Q14. "What did you not test?"

**Answer:**

> "I did not start the app, run a broadcast, call Gemini, execute the sandbox, load-test, or attempt an exploit. I read the source, schema, Compose files, Nginx configs, Caddyfile, and CI. So I can speak confidently about code paths and configuration, but not about latency, throughput, or security guarantees."

---

### Q15. "Why are there no migrations?"

**Answer:**

> "The project uses `prisma db push` in both dev and production, and `server/prisma/migrations/` is absent. That is fine for a fast-moving MVP with disposable data, but it gives no ordered history and no rollback. The fix is to baseline the current schema, switch to `prisma migrate deploy` in production, and run migrations as a one-shot deploy step."

---

## 7. The 60-second pitch

> "DevCast is an MVP live coding classroom. It separates the hard parts: Nginx ingests RTMP and emits low-latency HLS; React plays the video and hosts a Monaco editor; Express handles REST; a second Node process handles Socket.IO; Redis carries live state and cross-process events; Postgres is the durable store; a sandbox service runs code in Docker containers; and BullMQ plus Gemini produce hints asynchronously. The architecture is sensible and the code is readable. The main gaps are integrity and hardening: test answers are sent to viewers, the sandbox trusts the host Docker socket, logout does not revoke the refresh token, and there are no automated tests. I would fix those before calling it production-ready."

Five bullets to memorize:

1. **Two backend processes, one codebase:** API `3000`, WS `3001`.
2. **Postgres durable, Redis live:** state, replay, limits, queue, pub/sub.
3. **Video never touches Express:** RTMP -> Nginx -> HLS -> Caddy.
4. **Sandbox is sibling Docker containers**, not a microVM.
5. **AI is asynchronous but in-process**, with a circuit breaker and static fallback.

---

## 8. Whiteboard diagram

Draw this from memory. Label the arrows, not just the boxes.

```text
LIVE APP - FULL PATH

Browser (React 19 + Vite; Monaco; HLS.js; Socket.IO)
    |
    | HTTPS / WSS
    v
Caddy (:80 / :443)
    |  /api/ -> reverse_proxy api:3000
    |  /socket.io/ -> reverse_proxy ws:3001
    |  /hls/ -> file_server /var/hls/live
    |  /vod/ -> file_server /var/hls/vod
    v
API :3000
    |  Express REST + Prisma + BullMQ worker (AI worker in-process)
    v
PostgreSQL 16   <- durable source of truth
Redis 7         <- live state, replay, rate limits, queue

Sandbox :4000
    |
    v
Sibling containers launched by the sandbox

VIDEO PATH

OBS --RTMP :1935--> Nginx RTMP --HLS 1s--> /var/hls/live
    |
    | on_publish / on_publish_done
    v
    API :3000

Browser <-HTTPS /hls/*-- Caddy --> /var/hls/live
Browser <-HTTPS /vod/*-- Caddy --> /var/hls/vod
```

### 8.1 Trust boundaries

| Boundary | Inside | Outside | Main control |
|---|---|---|---|
| Browser | React state, tokens, Monaco | API, WS, HLS | JWT, CORS, CSP, input validation |
| Public edge | Caddy | Internet | TLS, route allowlist, upload size limits |
| Internal network | API, WS, Postgres, Redis, sandbox | Browser | Docker network isolation; no public ports in prod |
| Code execution | Child containers | Sandbox host | `--network none`, memory/CPU caps, volume mounts |
| Host | Docker daemon, `/opt/devcast/data` | Sandbox service | **Currently the weakest link: Docker socket** |

**Interview sentence:** "The trust boundary I would draw on the whiteboard is around the Docker socket, not around the child container. The child is constrained; the service that holds the socket is not."

---

## 9. Code-walk practice tasks

Do these on a branch. Do **not** run the destructive seed against a database you care about.

### Task 1 — Trace one submission end to end

Start at `client/src/lib/api.ts` and follow `submitSolution()`.

Expected path:

```text
StreamPage
  -> api.submitSolution()
    -> POST /api/submissions
      -> submissionRateLimit
      -> prisma.challengeSession.findUnique()
      -> executeSandbox()
        -> API preflight
        -> POST sandbox:4000/execute
          -> sandbox preflight
          -> docker run (per test)
      -> prisma.submission.upsert()
      -> enqueueAIEvaluation()
    -> response
  -> reducer SUBMISSION_RESULT
  -> ResultsPanel
```

### Task 2 — Prove the REST reaction is a no-op

1. Open `server/src/api-server.ts`; confirm it never calls `initSocketIO()`.
2. Open `server/src/ws-server.ts`; confirm it does.
3. Open `server/src/lib/socket.ts`; confirm `getIO()` throws when `io` is null.
4. Open `server/src/routes/streams.ts`; confirm the `catch` swallows the error and returns success.

Then write the failing test: call the route and assert a socket client receives the event.

### Task 3 — Restore live solution reveal

1. Compare the server's published event types with the client's `eventTypes` array.
2. Add `'solution_reveal'`.
3. Add a reducer test: initial challenge -> `SOLUTION_REVEAL` -> `solutionCode` set.
4. Add a socket integration test: publish -> client receives -> reducer updates.

### Task 4 — Make dev VOD work

1. Compare `media-server/nginx.conf` with `media-server/Dockerfile`.
2. Notice the missing `s3_upload.sh`.
3. Choose: copy the script, or point dev at `vod_process.sh`.
4. Run a short broadcast and verify the FLV, VOD playlist, and `vodUrl`.

### Task 5 — Add a real language guard

1. Add a supported-language set at the API boundary.
2. Return `400` with a clear message for unsupported languages.
3. Remove TypeScript from the seed, or implement a TypeScript branch.
4. Add tests for `cpp`, `python`, `javascript`, `typescript`, and `ruby`.

### Task 6 — Fix grading semantics

1. Write three test cases: exact string, whitespace-significant, JSON with different key order.
2. Run them through the current comparator and record the results.
3. Implement a typed comparator with an explicit mode per challenge.
4. Add regression tests for the false positive and the JSON key-order false negative.

---

## 10. Common confusions (interview traps)

| What people say | What is actually true |
|---|---|
| "Redis is just a cache." | It is live state, replay buffer, refresh allowlist, rate limiter, queue transport, and pub/sub. |
| "Socket.IO is raw WebSocket." | It is a protocol with rooms, acknowledgements, fallbacks, and an adapter. |
| "The sandbox is a microVM." | It is a Docker CLI service starting sibling containers through the host socket. |
| "Test cases are hidden." | The REST list is sanitized, but `challenge_start` and `session_snapshot` send the full set. |
| "Leaderboards are in `leaderboard_entries`." | That table is dead schema; leaderboards are computed from submissions. |
| "HLS is WebRTC." | HLS is segmented HTTP video; WebRTC is a different real-time transport. |
| "Caddy serves the API." | Caddy reverse-proxies `/api` and `/socket.io`, and serves `/hls` and `/vod` from disk. |
| "There is one backend process." | There are two: API `3000` and WS `3001`, from one codebase. |
| "The AI worker is a separate service." | It is a BullMQ worker inside the API process. |
| "`prisma db push` is migrations." | It syncs the schema directly; there is no migration history. |
| "Logout revokes the session." | The server route can revoke a refresh token, but the client never calls it. |
| "The sandbox enforces the challenge memory limit." | The API sends it; the runner ignores it and hardcodes 128 MB/256 MB. |

---

## 11. Key takeaways

1. The architecture is sound for an MVP; the guarantees are not there yet.
2. The two highest-risk issues are answer leakage and the Docker-socket sandbox.
3. The API and WS processes are separate; direct `getIO()` calls in API routes are a bug.
4. `solution_reveal` missing from `useSocket` is a one-line bug with a visible UX impact.
5. Logout clears storage but does not revoke the refresh token.
6. Grading is string-based, leaks expected outputs, ignores memory limits, and cannot run TypeScript.
7. VOD is a chain of small mismatches: dev script copy, 200-event cap, missing submission rebuild.
8. Rate limiting is fixed-window and fail-open; auth and WebSocket events are not limited.
9. There are no automated tests; CI only type-checks and builds.
10. The README's latency number is a claim, not a measurement in the repository.

---

## 12. Hinglish recap

DevCast ka architecture demo ke liye achha hai, lekin production ke liye kuch cheezein missing hain. Sabse badi problem: live `challenge_start` event me **saare test cases ke expected outputs** viewers ko chale jaate hain, isliye grading ka matlab khatam ho jaata hai. Doosri badi problem: sandbox container ke andar host ka Docker socket hai, aur `/execute` bina auth ke hai. Logout sirf browser ka `localStorage` clear karta hai, server se refresh token revoke nahi hota. `solution_reveal` server publish karta hai, lekin client us event ko sunta hi nahi. VOD me dev script missing hai, client sirf pehle 200 events leta hai, aur replay me aapki submission wapas nahi aati. TypeScript dikhta hai par runner me support nahi hai; memory limit bhi ignore hoti hai. Tests bilkul nahi hain, CI sirf type-check aur build karta hai.

---

## 13. Sources

### Backend

- [`server/src/api-server.ts`](../../server/src/api-server.ts)
- [`server/src/ws-server.ts`](../../server/src/ws-server.ts)
- [`server/src/config.ts`](../../server/src/config.ts)
- [`server/src/lib/socket.ts`](../../server/src/lib/socket.ts)
- [`server/src/lib/redis.ts`](../../server/src/lib/redis.ts)
- [`server/src/middleware/auth.ts`](../../server/src/middleware/auth.ts)
- [`server/src/middleware/rateLimit.ts`](../../server/src/middleware/rateLimit.ts)
- [`server/src/routes/auth.ts`](../../server/src/routes/auth.ts)
- [`server/src/routes/streams.ts`](../../server/src/routes/streams.ts)
- [`server/src/routes/challenges.ts`](../../server/src/routes/challenges.ts)
- [`server/src/routes/submissions.ts`](../../server/src/routes/submissions.ts)
- [`server/src/services/sandbox.ts`](../../server/src/services/sandbox.ts)
- [`server/src/services/ai-worker.ts`](../../server/src/services/ai-worker.ts)
- [`server/prisma/schema.prisma`](../../server/prisma/schema.prisma)
- [`server/prisma/seed.ts`](../../server/prisma/seed.ts)

### Sandbox

- [`sandbox/src/index.ts`](../../sandbox/src/index.ts)
- [`sandbox/src/preflight.ts`](../../sandbox/src/preflight.ts)
- [`sandbox/src/runner.ts`](../../sandbox/src/runner.ts)
- [`sandbox/Dockerfile`](../../sandbox/Dockerfile)

### Frontend

- [`client/src/lib/api.ts`](../../client/src/lib/api.ts)
- [`client/src/hooks/useSocket.ts`](../../client/src/hooks/useSocket.ts)
- [`client/src/hooks/useStreamState.ts`](../../client/src/hooks/useStreamState.ts)
- [`client/src/pages/StreamPage.tsx`](../../client/src/pages/StreamPage.tsx)
- [`client/src/components/LiveReactions.tsx`](../../client/src/components/LiveReactions.tsx)

### Infrastructure and quality

- [`docker-compose.yml`](../../docker-compose.yml)
- [`docker-compose.prod.yml`](../../docker-compose.prod.yml)
- [`Caddyfile`](../../Caddyfile)
- [`media-server/nginx.conf`](../../media-server/nginx.conf)
- [`media-server/nginx.prod.conf`](../../media-server/nginx.prod.conf)
- [`media-server/Dockerfile`](../../media-server/Dockerfile)
- [`media-server/s3_upload.sh`](../../media-server/s3_upload.sh)
- [`media-server/vod_process.sh`](../../media-server/vod_process.sh)
- [`.github/workflows/ci.yml`](../../.github/workflows/ci.yml)
- [`README.md`](../../README.md)

---

**Previous:** [`11_DATA_MODEL_AND_STORAGE.md`](11_DATA_MODEL_AND_STORAGE.md) · **Back to index:** [`00_START_HERE.md`](00_START_HERE.md)
