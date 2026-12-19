# 05 — Request and Data Flow

> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602`
> **Read this after:** [`04_LOCAL_DEVELOPMENT.md`](04_LOCAL_DEVELOPMENT.md)

This file traces what actually happens between the browser, the API, Redis, PostgreSQL, and the WS server.

---

## 1. The HTTP request lifecycle

```text
Browser
  │ HTTPS (production) / HTTP (development)
  ▼
Caddy ── /api/* ──► api:3000
  │
  ▼
Express app (server/src/api-server.ts)
  │
  ├─ app.set('trust proxy', 1)
  ├─ helmet(...)                 security headers + CSP
  ├─ cors({ origin: CORS_ORIGIN })
  ├─ express.json({ limit: '1mb' })
  ├─ GET /health
  ├─ GET /api/health
  ├─ GET /
  ├─ /uploads static
  ├─ route module
  │    ├─ authenticate        (Bearer JWT)
  │    ├─ requireRole(...)    (optional)
  │    ├─ rateLimit(...)      (optional)
  │    ├─ validateBody(...)   (optional)
  │    └─ handler
  └─ global error handler → 500 JSON
```

There is **no global rate limiter** and **no request ID / structured logging** layer. Each route handles its own validation.

### Error handling

`express-async-errors` is imported, so rejected async handlers reach the global error handler. That handler logs and returns:

```json
{ "error": "Internal server error" }
```

Most route files also use `try/catch` and return the same message themselves.

---

## 2. Auth flow

### 2.1 Register

```text
POST /api/auth/register
  body: { email, password, displayName, role }
  Zod: email ≤254, password 8–128, displayName 1–80, role VIEWER|INSTRUCTOR
        │
        ▼
  check email uniqueness
        │
        ▼
  bcrypt.hash(password, 12)
        │
        ▼
  INSERT users
        │
        ├─ access JWT { userId, role }, expires 15m
        └─ refresh JWT { userId, type:"refresh", jti }, expires 7d
             └─ Redis SET refresh:<userId>:<jti> "1" EX 604800
        │
        ▼
  201 { user, token, refreshToken }
        │
        ▼
  Client stores:
    localStorage.devcast_token
    localStorage.devcast_refresh_token
    localStorage.devcast_user
```

### 2.2 Login

Same token issuance. Wrong email or password returns `401 { error: "Invalid credentials" }` — the same message for both, which avoids revealing whether an email exists.

### 2.3 Authenticated request

```text
Axios request interceptor
  │ reads localStorage.devcast_token
  │ adds Authorization: Bearer <token>
  ▼
authenticate middleware
  │ jwt.verify(token, JWT_SECRET)
  │ sets req.userId, req.userRole
  ▼
route handler
```

### 2.4 Access-token expiry and refresh

```text
Request returns 401
  │
  ▼
Axios response interceptor (only once per request, `_retry` guard)
  │ reads localStorage.devcast_refresh_token
  ▼
POST /api/auth/refresh { refreshToken }
  │
  ├─ jwt.verify
  ├─ require type === "refresh" and jti present
  ├─ Redis GET refresh:<userId>:<jti> → must exist
  ├─ Redis DEL old key (rotation)
  ├─ load user
  └─ issue new access + new refresh
  ▼
Client stores both new tokens and retries the original request
```

If refresh fails, the client clears all three localStorage keys and redirects to `/login`.

### 2.5 Logout

There are two different behaviours:

| Path | What happens |
|---|---|
| `POST /api/auth/logout` | Verifies the refresh token and deletes its Redis `jti`. The token can no longer be refreshed. |
| Client `logout()` in `lib/api.ts` | **Only clears localStorage.** It does not call the endpoint. |

So a normal UI logout leaves the refresh token valid on the server until it expires (up to 7 days). The access token is stateless and remains valid until its 15-minute expiry regardless.

### 2.6 Password change

```text
PATCH /api/auth/password
  body: { currentPassword, newPassword }
  │
  ├─ verify current password with bcrypt
  ├─ hash new password (cost 12)
  ├─ UPDATE users
  └─ Redis KEYS refresh:<userId>:* → DEL all
```

This revokes all refresh tokens for that user. Existing access tokens still work until they expire.

> Client-side mismatch: `SettingsPage` validates new passwords at **6** characters, but the server requires **8**. A 6–7 character password fails at the API.

---

## 3. Complete endpoint inventory

### 3.1 API service (`:3000`)

| Method | Path | Auth | Role / limit | Main effect |
|---|---|---|---|---|
| GET | `/` | none | — | service info JSON |
| GET | `/health` | none | — | API health |
| GET | `/api/health` | none | — | API health |
| GET | `/uploads/*` | none | — | static local thumbnails |
| POST | `/api/auth/register` | none | Zod | create user + tokens |
| POST | `/api/auth/login` | none | Zod | tokens |
| GET | `/api/auth/me` | Bearer | — | current user |
| POST | `/api/auth/refresh` | none | Zod | rotate tokens |
| POST | `/api/auth/logout` | none | Zod | revoke refresh jti |
| PATCH | `/api/auth/me` | Bearer | Zod | update displayName/email |
| PATCH | `/api/auth/password` | Bearer | Zod | change password + revoke refreshes |
| GET | `/api/streams` | Bearer | — | paginated list + live viewer counts |
| GET | `/api/streams/:id` | Bearer | — | detail; `streamKey` only for owner |
| POST | `/api/streams` | Bearer | INSTRUCTOR | create stream with random key |
| PATCH | `/api/streams/:streamId/go-live` | Bearer | INSTRUCTOR + owner | status LIVE + Redis session |
| PATCH | `/api/streams/:streamId/end` | Bearer | INSTRUCTOR + owner | status ENDED + Redis delete + event |
| POST | `/api/streams/:streamId/chat` | Bearer | — | persist + broadcast chat |
| POST | `/api/streams/:streamId/reaction` | Bearer | — | **no-op in practice** (see below) |
| POST | `/api/streams/rtmp/auth` | none | form-urlencoded | allow/reject OBS publish |
| POST | `/api/streams/rtmp/done` | none | form-urlencoded | auto-end stream |
| PATCH | `/api/streams/by-key/:streamKey/vod-ready` | `X-Internal-Secret` | — | set `vodUrl` |
| GET | `/api/streams/:streamId/events` | Bearer | — | paginated VOD event history |
| GET | `/api/courses/my` | Bearer | INSTRUCTOR | own courses |
| POST | `/api/courses` | Bearer | INSTRUCTOR | create course |
| POST | `/api/challenges/generate-testcases` | Bearer | INSTRUCTOR | Gemini/template generation |
| GET | `/api/challenges` | Bearer | — | list; hides test answers for non-owners |
| POST | `/api/challenges` | Bearer | INSTRUCTOR | create challenge |
| POST | `/api/challenges/:streamId/trigger` | Bearer | INSTRUCTOR + owner + 1/60s | create session + `challenge_start` |
| POST | `/api/challenges/:streamId/end` | Bearer | INSTRUCTOR + owner | close session + `challenge_end` |
| POST | `/api/challenges/:streamId/reveal-solution` | Bearer | INSTRUCTOR + owner | store code + `solution_reveal` |
| POST | `/api/submissions/run` | Bearer | 20 / 300 s | execute, do not save |
| POST | `/api/submissions` | Bearer | 5 / 300 s | execute + upsert submission + enqueue AI |
| GET | `/api/submissions/leaderboard/:challengeSessionId` | Bearer | — | in-progress or final ranking |
| GET | `/api/submissions/my` | Bearer | — | history + summary |
| GET | `/api/submissions/:id` | Bearer | owner only | one submission |
| POST | `/api/uploads/image` | Bearer | INSTRUCTOR, ≤5 MB | Cloudinary or local |
| GET | `/api/leaderboard/global` | Bearer | — | top 50 + caller |
| GET | `/api/studio/overview` | Bearer | INSTRUCTOR | dashboard metrics |
| GET | `/api/studio/streams` | Bearer | INSTRUCTOR | paginated history |
| GET | `/api/studio/streams/:id` | Bearer | INSTRUCTOR + owner | per-stream analytics |

### 3.2 Sandbox service (`:4000`, internal)

| Method | Path | Auth | Purpose |
|---|---|---|---|
| POST | `/execute` | none (network-level isolation expected) | run code against test cases |
| GET | `/health` | none | health |

The sandbox has **no authentication**. It is not published in production; only the internal Docker network can reach it.

### 3.3 WS service (`:3001`)

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | health |
| WebSocket | `/socket.io/` | Socket.IO handshake with `auth.token` and `query.streamId` |

---

## 4. Stream lifecycle flow

### 4.1 Create a stream

```text
POST /api/streams { title, courseId, thumbnailUrl? }
  │
  ├─ requireRole(INSTRUCTOR)
  ├─ load course
  ├─ course.instructorId must equal req.userId
  ├─ streamKey = crypto.randomBytes(32).toString('hex')   // 64 hex chars
  ├─ INSERT stream { status: SCHEDULED }
  └─ 201 { stream: { id, title, streamKey, status, thumbnailUrl } }
```

The key is returned only at creation. Later, `GET /api/streams/:id` includes it only when the caller owns the course's stream.

### 4.2 Go live

```text
PATCH /api/streams/:streamId/go-live { hlsUrl }
  │
  ├─ INSTRUCTOR + stream owner
  ├─ reject if this instructor already has another LIVE stream → 409
  ├─ UPDATE stream { status: LIVE, hlsUrl, startedAt: now }
  └─ Redis HSET session:<streamId>
       status="live"
       hls_url=<hlsUrl or "">
       viewer_count="0"
       instructor_id=<userId>
       seq="0"
```

No `stream_start` event is published. Viewers discover the new state by fetching the stream or connecting and receiving a snapshot.

The client constructs the HLS URL itself:

- Local: `http://localhost:8080/hls/<streamKey>.m3u8`
- Non-local: `${window.location.origin}/hls/<streamKey>.m3u8`

The server does not validate that the URL is reachable.

### 4.3 End stream

```text
PATCH /api/streams/:streamId/end
  │
  ├─ INSTRUCTOR + owner
  ├─ UPDATE stream { status: ENDED, endedAt: now }
  ├─ DEL session:<streamId>
  └─ publishStreamEvent("stream_end", {})
```

`publishStreamEvent` still works after the session hash is deleted because it uses the separate `stream:<id>:seq` key and the events ZSET.

### 4.4 OBS disconnect

```text
OBS stops
  │
  ▼
Nginx on_publish_done → POST /api/streams/rtmp/done (name=<streamKey>)
  │
  ├─ find stream by key
  ├─ if status === LIVE:
  │    ├─ UPDATE status ENDED, endedAt
  │    ├─ DEL session
  │    └─ publishStreamEvent("stream_end")
  └─ always return 200
```

If the instructor already ended the stream, the callback does nothing.

---

## 5. Challenge flow

### 5.1 Trigger

```text
POST /api/challenges/:streamId/trigger { challengeId, durationSeconds? }
  │
  ├─ INSTRUCTOR + stream owner
  ├─ rate limit: 1 per 60 s per stream
  ├─ stream must exist and be LIVE
  ├─ challenge must exist
  ├─ UPDATE all ACTIVE ChallengeSessions for this stream → CLOSED
  ├─ INSERT ChallengeSession { ACTIVE, durationSeconds }
  ├─ Redis HSET session:<streamId>
  │    current_challenge_session_id = <session.id>
  │    challenge_started_at = <ms timestamp>
  └─ publishStreamEvent("challenge_start", {
       sessionId,
       challenge: { id, title, description, starterCode, language, sampleTestCases },
       durationSeconds,
       startedAt
     })
```

**Not checked:** the challenge's `courseId` is not compared to the stream's `courseId`, and `durationSeconds` is not range-validated. A stream owner can trigger any challenge by ID.

**Test visibility:** `sampleTestCases` is actually the **entire** `config.test_cases` array, including `expected_output`. The same full array is also sent in the session snapshot. The UI calls them "Sample Test Cases", but there is no separate hidden-test set. A determined viewer can read expected outputs from the network response.

### 5.2 End

```text
POST /api/challenges/:streamId/end
  ├─ INSTRUCTOR + owner
  ├─ find ACTIVE session; 404 if none
  ├─ UPDATE status CLOSED, endedAt
  ├─ Redis HDEL current_challenge_session_id, challenge_started_at
  └─ publishStreamEvent("challenge_end", { sessionId })
```

The solution code stored in Redis is **not** deleted when the challenge ends. It remains part of the session hash until the stream ends.

### 5.3 Reveal solution

```text
POST /api/challenges/:streamId/reveal-solution { code }
  ├─ INSTRUCTOR + owner
  ├─ code must be a string
  ├─ Redis HSET session:<streamId> solution_code=<code>
  └─ publishStreamEvent("solution_reveal", { code })
```

There is no check that a challenge session is active, and no check that the code is the actual solution.

> **Client gap:** `useSocket` does not listen for `solution_reveal`, although `useStreamState` has a handler for it. Live viewers will not receive the reveal through the normal event listener. They may still see it in a later snapshot, because the snapshot includes `solution_code` when a challenge is active.

### 5.4 Late join / reconnect snapshot

```text
Socket connects or sends reconnect_request
  │
  ├─ Redis HGETALL session:<streamId>
  ├─ if no Redis status, fall back to DB stream.hlsUrl/status
  ├─ if current_challenge_session_id:
  │    ├─ load ChallengeSession + Challenge from DB
  │    └─ include title, description, starterCode, language,
  │       durationSeconds, startedAt, solutionCode, sampleTestCases
  ├─ find this user's Submission for the active session
  └─ emit session_snapshot { hlsUrl, status, viewerCount,
                              currentChallenge, mySubmission }
```

The snapshot's `seq` comes from `session.seq`. Nothing updates that field after go-live sets it to `"0"`, while `publishStreamEvent` increments `stream:<id>:seq`. So the snapshot seq can be stale; the following `event_replay` repairs the client's `lastSeq`.

---

## 6. Submit-and-hint flow

This is the most important write path.

```text
Viewer clicks Submit
  │
  ▼
POST /api/submissions { code, language, challengeSessionId }
  │
  ├─ Bearer auth
  ├─ rate limit 5 / 300 s per (userId, challengeSessionId)
  ├─ require code, language, challengeSessionId
  ├─ load ChallengeSession + Challenge + Stream
  ├─ require session.status === ACTIVE
  ├─ read config.test_cases, time_limit_ms (default 5000), memory_limit_mb (default 128)
  │
  ├─ executeSandbox()
  │    ├─ API preflight (regex)
  │    ├─ POST http://sandbox:4000/execute (timeout sandboxTimeoutMs + 2 s)
  │    └─ sandbox preflight + docker run per test
  │
  ├─ build testResults = { passed, total, cases }
  ├─ UPSERT Submission ON (challengeSessionId, userId)
  │    create: code, language, status, testResults, executionTimeMs
  │    update: same, aiHint=null, aiScore=null
  ├─ enqueueAIEvaluation(...)  // fire-and-forget
  └─ 202 { submissionId, testResults, executionTimeMs, status: "evaluating" }
```

Then, asynchronously:

```text
BullMQ job "evaluate"
  │
  ├─ Gemini hint (or static fallback)
  ├─ validate hint length/leakage
  ├─ UPDATE Submission
  │    aiHint, aiScore, aiEvaluatedAt, status=AI_EVALUATED
  └─ publishToUser(userId, "hint_ready", { submissionId, hint, userId })
       │
       ▼
     Redis emitter → room user:<userId> → all of that user's sockets
```

The HTTP response does **not** wait for Gemini. The client immediately shows test results and "Analyzing your code…" until `hint_ready` arrives.

### Re-submission behaviour

- The composite unique key `(challengeSessionId, userId)` means **one row per user per session**.
- A second submit updates the same row and clears the previous hint and score.
- The client increments a local `submitCount` for the "Re-submitted ×N" badge.
- There is no submission history per session; only the latest code and result survive.

### What happens if the sandbox fails

`runCodeAgainstTests` catches the error and returns:

```json
{
  "testResults": {
    "passed": 0,
    "total": <test case count>,
    "cases": [],
    "error": "<message>"
  },
  "executionTimeMs": null,
  "status": "ERROR"
}
```

The submission is still saved with `status: ERROR`. The AI job is still enqueued, so the user may still get a hint.

---

## 7. Leaderboard flow

### 7.1 Per-challenge session

```text
GET /api/submissions/leaderboard/:challengeSessionId
  │
  ├─ session must exist
  ├─ if session is ACTIVE  → { leaderboard: [], status: "in_progress" }
  └─ if CLOSED:
       ├─ load submissions with status EXECUTED|AI_EVALUATED|ERROR
       ├─ score = round(passed / total * 100)
       ├─ sort by score DESC, then executionTimeMs ASC
       └─ { leaderboard: [{rank,user,time,score,passed,total,isMe}],
            status: "completed" }
```

The client's `Leaderboard` component calls this every 5 seconds while mounted.

### 7.2 Global leaderboard

```text
GET /api/leaderboard/global
  │
  ├─ only submissions in CLOSED challenge sessions
  ├─ per user:
  │    points              = sum of each submission's score
  │    challengesCompleted = count of 100% submissions
  │    attempts            = count of submissions
  │    totalMs             = sum of execution times (null → 0)
  ├─ sort by points DESC, completed DESC, totalMs ASC
  └─ top 50 + `me` + totalRanked
```

### 7.3 What is not used

`LeaderboardEntry` exists in the database but no application route reads or writes it. Both leaderboards are derived from `Submission` at query time.

---

## 8. Event contract

### 8.1 Envelope

Most broadcast events use:

```json
{
  "type": "challenge_start",
  "seq": 12,
  "streamId": "uuid",
  "payload": { "...": "..." },
  "serverTime": 1760000000000
}
```

Exceptions:

| Event | Shape exception |
|---|---|
| `viewer_count_update` | no `seq` |
| `session_snapshot` | has `seq` but payload is the state object |
| `event_replay` | no `seq`; payload contains an array |
| `hint_ready` | no `seq`/`streamId`; 1:1 only |
| `stream_reaction` | no `seq`; ephemeral |
| `pong_server` | only `{ serverTime }` |

### 8.2 Server → client

| Event | Emitted by | Persisted? | Consumed by |
|---|---|---|---|
| `session_snapshot` | `lib/socket.ts` on connect/reconnect | no | `useStreamState` |
| `event_replay` | `lib/socket.ts` on connect/reconnect | no (reads Redis ZSET) | `useStreamState` |
| `viewer_count_update` | `lib/socket.ts` connect/disconnect/reconcile | no | `useStreamState`, studio monitor |
| `challenge_start` | `routes/challenges.ts` via `publishStreamEvent` | yes | `useStreamState` |
| `challenge_end` | same | yes | `useStreamState` |
| `solution_reveal` | same | yes | reducer supports it, but `useSocket` does not subscribe |
| `stream_end` | `routes/streams.ts` (end + RTMP done) | yes | `useStreamState` |
| `chat_message` | `routes/streams.ts` chat | yes | `useStreamState` |
| `hint_ready` | `ai-worker.ts` via `publishToUser` | no | `useStreamState` |
| `stream_reaction` | WS `send_reaction` handler | no | `StreamPage` particle overlay |
| `pong_server` | WS `ping_client` handler | no | no client handler |

### 8.3 Client → server

| Event | Handler | Rate limited? | Notes |
|---|---|---|---|
| `reconnect_request` | resend snapshot + replay | no | argument `lastSeq` is ignored |
| `ping_client` | immediate `pong_server` | no | not used by the current client |
| `send_reaction` | broadcast to stream room | no | emoji sliced to 8 chars |

### 8.4 Events that are listened for but never published

- `submission_ack`
- `leaderboard_update`

`LiveMonitorPanel` increments its submission counter on these, so the counter does not reflect real submissions. `useSocket` also lists them, but nothing emits them.

---

## 9. Redis keys and lifecycle

| Key | Type | Written by | Read by | Lifetime |
|---|---|---|---|---|
| `session:<streamId>` | hash | go-live, trigger, reveal, connects | snapshot, trigger, end | until stream end or eviction |
| `stream:<streamId>:seq` | string | `publishStreamEvent` | `publishStreamEvent` | no TTL |
| `stream:<streamId>:events` | sorted set | `publishStreamEvent` | reconnect replay | capped to 100 newest |
| `refresh:<userId>:<jti>` | string | login/register/refresh | refresh | 7 days |
| `ratelimit:sub:<userId>:<sessionId>` | string counter | submit | submit | 300 s |
| `ratelimit:run:<userId>:<sessionId>` | string counter | run | run | 300 s |
| `ratelimit:hint:<userId>:<sessionId>` | string counter | **unused** | **unused** | 3600 s |
| `ratelimit:trigger:<streamId>` | string counter | trigger | trigger | 60 s |
| BullMQ internal keys | various | AI worker | AI worker | queue policy |

### Session hash fields

| Field | Set when | Meaning |
|---|---|---|
| `status` | go-live | `"live"` |
| `hls_url` | go-live | stream URL (may be empty) |
| `viewer_count` | go-live + connects | current count (can be stale without reconciliation) |
| `instructor_id` | go-live | owner |
| `seq` | go-live | initialized to `"0"`; not updated later |
| `current_challenge_session_id` | trigger | active session |
| `challenge_started_at` | trigger | ms timestamp |
| `solution_code` | reveal | latest revealed code |

There is **no TTL** on `session:<streamId>`. A crash that skips both end routes can leave a stale session hash until Redis restarts/evicts or another stream ends.

### Rate-limiter behaviour

`rateLimit()` uses `INCR` + `EXPIRE` on first increment. This is a fixed window, not a true sliding window. It can allow up to roughly twice the limit across a window boundary. If Redis is unavailable, the middleware **fails open** and lets the request through.

`hintRateLimit` is defined but not attached to any route. AI hints are automatic after submit, not requested on demand.

---

## 10. VOD replay flow

```text
Stream ends and VOD is produced
  │
  ▼
Media server transcodes FLV → HLS VOD and calls:
PATCH /api/streams/by-key/:streamKey/vod-ready
  header: X-Internal-Secret
  body: { vodUrl }
  │
  ▼
DB stream.vodUrl = <url>
  │
  ▼
Viewer opens /stream/:id
  │ GET /api/streams/:id → status ENDED + vodUrl
  ├─ set isVod = true
  ├─ dispatch snapshot with hlsUrl = vodUrl
  └─ GET /api/streams/:id/events?page=1&limit=200 (default)
       │
       ▼
  VideoPlayer onTimeUpdate → videoTime
       │
       ▼
  RESET_AND_REPLAY { events, targetTime, streamStartedAt }
       │
       ├─ targetServerTime = streamStartedAt + videoTime * 1000
       ├─ replay events with serverTime ≤ target
       ├─ rebuild currentChallenge, chat, solution
       └─ set lastSeq
```

Caveats:

- Only the first 200 events are fetched by default (maximum 1000 per request), and `StreamPage` does not paginate. Long streams may replay an incomplete event history.
- The replay loop breaks on the first event after the target time, relying on ascending `serverTime`; the API sorts by `seq`.
- `mySubmission` is not reconstructed by replay.
- VOD playback uses the same player, which always renders a LIVE badge in its active state.

---

## 11. Common confusions

### "The API broadcasts directly to sockets."

Only when it uses `publishStreamEvent` or `publishToUser` (Redis emitter). `getIO()` is unavailable in the API process. The reaction route calls `getIO()`, catches the error, and returns success, so **reactions sent through the REST route do nothing**. The working path is the Socket.IO `send_reaction` event used by `StreamPage`.

### "The challenge route is under `/api/streams`."

The comments in `challenges.ts` say `/api/streams/:streamId/challenges/...`, but the router is mounted at `/api/challenges`. The real paths are:

```text
POST /api/challenges/:streamId/trigger
POST /api/challenges/:streamId/end
POST /api/challenges/:streamId/reveal-solution
```

The client uses the real paths.

### "`GET /api/challenges/sessions` exists."

`client/src/lib/api.ts` exports `listChallengeSessions()` calling `/api/challenges/sessions`, but no such route exists. The function is unused.

### "The leaderboard is pushed live."

It is polled every 5 seconds. No `leaderboard_update` event is published.

### "The hint is broadcast to the class."

No. `publishToUser` targets `user:<userId>`. Each viewer gets only their own hint.

### "`session_snapshot` comes from Redis only."

It falls back to PostgreSQL for `hlsUrl` and `status` when the Redis hash has no `status`. The current challenge still requires the Redis pointer.

### "`stream_key` is public."

No. `GET /api/streams/:id` includes it only when `isOwner` is true. The list endpoint never includes it.

### "The test cases shown in the UI are samples."

They are the full test-case config, including expected outputs. There is no hidden set.

---

## 12. Key takeaways

1. Authentication is JWT access + rotating refresh, with refresh state in Redis.
2. Error paths are mostly uniform JSON with a generic 500 message.
3. The API/WS split forces all broadcasts through Redis.
4. Submissions are upserts: one row per user per challenge session.
5. Test results are synchronous; AI hints are asynchronous.
6. Challenge start/end/solution events are persisted; viewer counts and reactions are not.
7. The session hash has no TTL and its `seq` field is not maintained.
8. Leaderboards are computed from submissions, not from `LeaderboardEntry`.

---

## 13. Hinglish recap

Login ke baad do token milte hain: 15-minute access token aur 7-day refresh token. Refresh token Redis me stored hota hai, isliye rotate/revoke ho sakta hai — lekin UI logout sirf localStorage clear karta hai, server ko batata nahi. Submit par pehle sandbox chalta hai, result turant milta hai, phir AI job background me jaati hai. API process ke paas Socket.IO nahi hota, isliye broadcast Redis emitter se hota hai. Isi wajah se REST reaction route kaam nahi karta; WS wala reaction kaam karta hai. Challenge ke saare test cases (expected output ke saath) client ko chale jaate hain — "sample" sirf naam hai.

---

## 14. Sources

- [`server/src/api-server.ts`](../../server/src/api-server.ts)
- [`server/src/routes/auth.ts`](../../server/src/routes/auth.ts)
- [`server/src/routes/streams.ts`](../../server/src/routes/streams.ts)
- [`server/src/routes/challenges.ts`](../../server/src/routes/challenges.ts)
- [`server/src/routes/submissions.ts`](../../server/src/routes/submissions.ts)
- [`server/src/routes/leaderboard.ts`](../../server/src/routes/leaderboard.ts)
- [`server/src/middleware/rateLimit.ts`](../../server/src/middleware/rateLimit.ts)
- [`server/src/lib/socket.ts`](../../server/src/lib/socket.ts)
- [`server/src/services/ai-worker.ts`](../../server/src/services/ai-worker.ts)
- [`client/src/lib/api.ts`](../../client/src/lib/api.ts)
- [`client/src/hooks/useSocket.ts`](../../client/src/hooks/useSocket.ts)
- [`client/src/hooks/useStreamState.ts`](../../client/src/hooks/useStreamState.ts)
- [`client/src/pages/StreamPage.tsx`](../../client/src/pages/StreamPage.tsx)

---

**Previous:** [`04_LOCAL_DEVELOPMENT.md`](04_LOCAL_DEVELOPMENT.md) · **Next:** [`06_LIVE_VIDEO_PIPELINE.md`](06_LIVE_VIDEO_PIPELINE.md)
