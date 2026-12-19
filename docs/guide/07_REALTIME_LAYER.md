# 07 — Realtime Layer (Socket.IO, Rooms, Events)

> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602`
> **Read this after:** [`05_REQUEST_AND_DATA_FLOW.md`](05_REQUEST_AND_DATA_FLOW.md) and [`06_LIVE_VIDEO_PIPELINE.md`](06_LIVE_VIDEO_PIPELINE.md)
> **Scope:** static code reading only. No socket connection, load test, or reconnect test was run.

This file explains how live state reaches the browser: who connects where, which rooms exist, which events are persisted, and what happens on reconnect.

---

## 1. The most important idea: the API and the WebSocket server are two processes

```text
                         ┌──────────────────────────────┐
                         │ Browser                      │
                         │ React + socket.io-client     │
                         └───────┬──────────────┬───────┘
                     HTTPS REST  │              │  WSS (Socket.IO)
                                 ▼              ▼
                    ┌──────────────────┐  ┌──────────────────┐
                    │ Caddy / Vite     │  │ Caddy / Vite     │
                    │ proxy            │  │ proxy            │
                    └────────┬─────────┘  └────────┬─────────┘
                             │                     │
                             ▼                     ▼
                    ┌──────────────────┐  ┌──────────────────┐
                    │ API server       │  │ WS server        │
                    │ api-server.ts    │  │ ws-server.ts     │
                    │ port 3000        │  │ port 3001        │
                    │                  │  │                  │
                    │ Express routes   │  │ Socket.IO +      │
                    │ BullMQ worker    │  │ Redis adapter    │
                    │ NO `io` object   │  │ NO HTTP routes   │
                    └────────┬─────────┘  └────────┬─────────┘
                             │                     │
                             ├──────────┬──────────┤
                             ▼          ▼          ▼
                    ┌────────────┐ ┌────────┐ ┌──────────────┐
                    │ PostgreSQL │ │ Redis  │ │ Redis        │
                    │ events,    │ │ session│ │ pub/sub      │
                    │ snapshots  │ │ replay │ │ adapter      │
                    └────────────┘ └────────┘ └──────────────┘
```

| Fact | Evidence |
|---|---|
| REST API runs on `3000` | `server/src/api-server.ts`, `config.port` |
| Socket.IO runs on `3001` | `server/src/ws-server.ts`, `config.wsPort` |
| The API process never calls `initSocketIO()` | `api-server.ts` comment: "Socket.IO has been moved to ws-server.ts" |
| The WS process has no API routes, only `/health` | `ws-server.ts` |
| Cross-process events use a Redis emitter | `publishStreamEvent()` / `publishToUser()` in `lib/socket.ts` |

**Why the split?** Socket.IO connections are long-lived. Keeping them in a separate process means you can restart or scale the HTTP API without dropping every viewer, and you can scale the WS process independently. The cost is that the API cannot call `io.emit()` directly.

### The consequence you must remember

`getIO()` throws `"Socket.IO not initialized"` inside the API process. Any API route that calls it will not broadcast anything. Most routes correctly use `publishStreamEvent()`; the reaction route is the exception (see §9).

---

## 2. Handshake and authentication

### 2.1 Client side

`client/src/hooks/useSocket.ts`:

```text
const token = getToken()                    // localStorage "devcast_token"
const socket = io(WS_URL, {
  auth: { token },
  query: { streamId },
  transports: ['websocket', 'polling'],
  reconnection: true,
  reconnectionAttempts: Infinity,
  reconnectionDelay: 500,
  reconnectionDelayMax: 30000,
  timeout: 20000
})
```

`WS_URL` is `VITE_WS_URL` or `window.location.origin`. Production builds the client with an empty `VITE_WS_URL`, so the browser connects to the same origin and Caddy forwards `/socket.io/*` to `ws:3001`.

### 2.2 Server side

```text
token = socket.handshake.auth.token || socket.handshake.query.token
if no token            → reject "Authentication required"
jwt.verify(token, JWT_SECRET)
if invalid/expired     → reject "Invalid token"
store socket.userId, socket.role
streamId = socket.handshake.query.streamId
if no streamId         → socket.disconnect(true)
```

Verified properties:

- The token is an **access token** (default 15 minutes), not a refresh token.
- The server does **not** re-check the token after the handshake.
- The server does **not** check that the user is enrolled in the course, nor that the stream exists, nor that it is live.
- Any authenticated user who knows a `streamId` can join its room.
- The token may also arrive in the query string, which would put it in URLs and proxy logs; the client uses the `auth` field instead.

### 2.3 What happens when the access token expires

```text
Access token expires after 15m
        │
        ├─ Existing socket: stays connected (no re-validation)
        │
        └─ Later reconnect: handshake fails "Invalid token"
                │
                ├─ useSocket has no refresh logic
                ├─ connect_error is only logged
                └─ Viewer must reload the page (or re-login) to get a new token
```

The Axios client refreshes REST tokens on `401`, but `useSocket` does not share that interceptor. This is a real gap for long sessions.

---

## 3. Rooms

Two rooms are joined per socket:

| Room | Joined when | Used for |
|---|---|---|
| `stream:<streamId>` | On connection | Broadcasts to everyone watching that stream |
| `user:<userId>` | On connection | 1:1 messages such as `hint_ready` |

```text
stream:8f3c...                         user:u1
┌───────────────────────────┐         ┌──────────────────┐
│ viewer A socket           │         │ viewer A tab 1   │
│ viewer A second tab       │         │ viewer A tab 2   │
│ viewer B socket           │         └──────────────────┘
│ instructor socket         │
└───────────────────────────┘
```

Notes:

- Multiple tabs are multiple sockets. The viewer count counts sockets, not people.
- A user in two tabs receives `hint_ready` twice (once per socket in `user:<userId>`).
- There is no `leave` handler. Leaving is just disconnecting.
- Room names use the raw database IDs; no prefix escaping is needed because UUIDs contain only hex and dashes.

---

## 4. Connect sequence

```text
Browser                   WS server                 Redis                 PostgreSQL
   │                          │                       │                       │
   │ connect(token, streamId) │                       │                       │
   ├─────────────────────────►│                       │                       │
   │                          │ jwt.verify            │                       │
   │                          │ join stream:<id>      │                       │
   │                          │ join user:<userId>    │                       │
   │                          │ HINCRBY viewer_count  │                       │
   │                          ├──────────────────────►│                       │
   │                          │ HGETALL session:<id>  │                       │
   │                          ├──────────────────────►│                       │
   │                          │ (if empty: SELECT stream)                     │
   │                          ├───────────────────────────────────────────────►
   │                          │ SELECT challenge_session + challenge          │
   │                          ├───────────────────────────────────────────────►
   │                          │ SELECT submission (user + session)            │
   │                          ├───────────────────────────────────────────────►
   │◄─────────────────────────┤ session_snapshot      │                       │
   │                          │ ZRANGE stream:<id>:events                     │
   │                          ├──────────────────────►│                       │
   │◄─────────────────────────┤ event_replay (last ≤100 events)               │
   │                          │ HGET viewer_count     │                       │
   │                          ├──────────────────────►│                       │
   │◄─────────────────────────┤ viewer_count_update (whole room)              │
   │                          │ UPDATE peakViewers if higher                  │
   │                          ├───────────────────────────────────────────────►
```

### 4.1 Snapshot payload

`sendSessionSnapshot()` emits:

```json
{
  "type": "session_snapshot",
  "seq": 0,
  "streamId": "<id>",
  "payload": {
    "hlsUrl": "…m3u8 or null",
    "status": "live | scheduled | ended",
    "viewerCount": 3,
    "currentChallenge": {
      "sessionId": "…",
      "id": "…",
      "title": "…",
      "description": "…",
      "starterCode": "…",
      "language": "python",
      "durationSeconds": 120,
      "startedAt": 1760000000000,
      "solutionCode": "only if previously revealed",
      "sampleTestCases": [ { "input": "…", "expected_output": "…" } ]
    },
    "mySubmission": {
      "id": "…",
      "status": "EXECUTED | AI_EVALUATED | ERROR",
      "testResults": { "passed": 2, "total": 3, "cases": [] },
      "aiHint": "…"
    }
  },
  "serverTime": 1760000000123
}
```

Two important observations:

1. `sampleTestCases` is the **full** `config.test_cases` array, including `expected_output`. Viewers can read every expected answer in the snapshot and in the challenge drawer. There are no hidden tests.
2. `seq` comes from `session.seq`, which is written as `"0"` by `/go-live` and never updated. The real event counter is the separate key `stream:<id>:seq`. A snapshot's `seq` is therefore stale, usually `0`.

### 4.2 Replay payload

```json
{
  "type": "event_replay",
  "streamId": "<id>",
  "payload": { "events": [ /* up to ~100 envelopes */ ] },
  "serverTime": 1760000000123
}
```

Replay is read from `stream:<id>:events`, a Redis sorted set scored by `serverTime`. `publishStreamEvent()` trims it with `ZREMRANGEBYRANK 0 -101`, which keeps roughly the newest 100 events. Replay contains persisted events only: challenge start/end, solution reveal, stream end, and chat.

Replay does **not** contain reactions, viewer-count updates, hints, or snapshots.

---

## 5. Event contract

### 5.1 Normal envelope

```ts
interface ServerEvent {
  type: string;
  seq: number;
  streamId: string;
  payload: unknown;
  serverTime: number;   // epoch ms
}
```

Events created by `publishStreamEvent()` follow this shape exactly.

### 5.2 Who emits what

| Event | Emitted by | Persisted in Postgres | In Redis replay | Room | Client listens |
|---|---|---|---|---|---|
| `session_snapshot` | WS on connect | no | no | one socket | yes |
| `event_replay` | WS on connect | no (reads DB/Redis history) | no | one socket | yes |
| `challenge_start` | API trigger route | yes | yes | `stream:<id>` | yes |
| `challenge_end` | API end route | yes | yes | `stream:<id>` | yes |
| `solution_reveal` | API reveal route | yes | yes | `stream:<id>` | **no — bug** |
| `stream_end` | API end / RTMP done | yes | yes | `stream:<id>` | yes |
| `chat_message` | API chat route | yes | yes | `stream:<id>` | yes |
| `hint_ready` | AI worker | no event row; hint saved on submission | no | `user:<id>` | yes |
| `viewer_count_update` | WS connect/disconnect/reconciler | no | no | `stream:<id>` | yes |
| `stream_reaction` | WS `send_reaction` handler | no | no | `stream:<id>` | yes |
| `pong_server` | WS `ping_client` handler | no | no | one socket | **no** |
| `submission_ack` | never emitted | — | — | — | listed but unused |
| `leaderboard_update` | never emitted | — | — | — | listed but unused |

### 5.3 Envelope exceptions

Not every message is a perfect `ServerEvent`:

- `viewer_count_update` has `type`, `streamId`, `payload`, `serverTime` but **no `seq`**.
- `pong_server` is just `{ serverTime }`.
- `stream_reaction` is a flat object `{ id, emoji, userId, timestamp }`; the client adds `type` locally.
- `hint_ready` has `type`, `payload`, `serverTime`, but **no `streamId` and no `seq`**.

This is why the client reducer mostly reads `action.payload.payload || action.payload` instead of assuming one fixed shape.

### 5.4 `seq` semantics

```text
publishStreamEvent(streamId, type, payload)
        │
        ├─ INCR stream:<streamId>:seq        → seq = 1, 2, 3, …
        ├─ INSERT stream_events (seq, type, payload, server_time)
        ├─ ZADD stream:<streamId>:events serverTime <json>
        ├─ ZREMRANGEBYRANK … 0 -101          → keep newest ~100
        └─ emitter.to(`stream:<id>`).emit(type, event)
```

- `seq` is per stream and monotonically increasing.
- It is saved in Postgres as an `Int`.
- It is **not** the same as `session.seq`.
- If the process dies between `INCR` and the database insert, that `seq` is skipped forever. Gaps are possible.
- `serverTime` is used as the replay sort score; two events in the same millisecond have no guaranteed order.

---

## 6. Trace: chat message

```text
Viewer A            API :3000                 Redis              WS :3001           All viewers
   │                   │                        │                  │                   │
   │ POST /api/streams/:id/chat                │                  │                   │
   │ { message }       │                        │                  │                   │
   ├──────────────────►│                        │                  │                   │
   │                   │ authenticate JWT       │                  │                   │
   │                   │ SELECT user            │                  │                   │
   │                   │ INCR stream:id:seq     │                  │                   │
   │                   ├───────────────────────►│                  │                   │
   │                   │ INSERT stream_events   │                  │                   │
   │                   │ ZADD replay + trim     │                  │                   │
   │                   ├───────────────────────►│                  │                   │
   │                   │ emitter.to(stream:id)  │                  │                   │
   │                   ├───────────────────────►│  pub/sub         │                   │
   │                   │                        ├─────────────────►│                   │
   │                   │                        │                  │ chat_message      │
   │                   │                        │                  ├──────────────────►│
   │◄──────────────────┤ 201 { success: true }  │                  │                   │
```

Client handling:

```text
useSocket receives "chat_message"
  → StreamPage handleSocketEvent
  → useStreamState CHAT_MESSAGE
  → append { id: `${seq}-${serverTime}`, user, message, isInstructor, timestamp }
  → keep last 100
  → lastSeq = max(lastSeq, seq)
```

Verified limits and gaps:

- Message is trimmed and truncated to **500 characters** on the server.
- The route checks authentication only. Any logged-in user can post to any stream, including a scheduled or ended one.
- There is **no chat rate limit**.
- The route does not verify that the stream exists; it will persist an event for a random ID and PostgreSQL will reject the foreign key, producing a `500`.
- Chat is stored in Postgres, so it survives Redis cleanup and is available to VOD replay.

---

## 7. Trace: challenge start, hint, and reveal

### 7.1 Challenge start

```text
Instructor UI          API :3000                     PostgreSQL / Redis            Viewers
     │                     │                                │                        │
     │ POST /challenges/:streamId/trigger                  │                        │
     │ { challengeId, durationSeconds }                    │                        │
     ├────────────────────►│                                │                        │
     │                     │ requireRole(INSTRUCTOR)        │                        │
     │                     │ requireStreamOwner()           │                        │
     │                     │ rate limit 1/min per stream    │                        │
     │                     │ stream.status === LIVE ?       │                        │
     │                     │ challenge exists ?             │                        │
     │                     │ close old ACTIVE sessions      │                        │
     │                     │ create ChallengeSession        │                        │
     │                     │ HSET session:<id>              │                        │
     │                     │   current_challenge_session_id │                        │
     │                     │   challenge_started_at         │                        │
     │                     │ publish challenge_start        │                        │
     │                     ├───────────────────────────────►│                        │
     │                     │                                │  emit to stream room   │
     │                     │                                ├───────────────────────►│
     │◄────────────────────┤ { sessionId, startedAt, seq }  │                        │
```

Details worth knowing:

- The handler closes existing `ACTIVE` sessions directly in the database. It does **not** publish `challenge_end` for them, so viewers may never see the old challenge close.
- It does **not** clear `solution_code` from the Redis session. If the instructor revealed a solution for the previous challenge, the new challenge's snapshot can contain that old solution.
- It does **not** verify that the challenge belongs to the stream's course. Any challenge ID that exists can be triggered.
- The timer is enforced only in the browser. The server never auto-closes a session when `durationSeconds` elapses; the instructor must call `/end`, and `/submissions` accepts work while `status === 'ACTIVE'`.

### 7.2 Hint delivery (1:1)

```text
Viewer        API submit route        BullMQ worker              Gemini (external)
  │                  │                     │                          │
  │ POST /submissions│                     │                          │
  ├─────────────────►│                     │                          │
  │                  │ sandbox run         │                          │
  │                  │ UPSERT submission   │                          │
  │                  │ enqueue job         │                          │
  │                  ├────────────────────►│                          │
  │◄─────────────────┤ 202 evaluating      │                          │
  │                  │                     │ generateContent          │
  │                  │                     ├─────────────────────────►│
  │                  │                     │◄─────────────────────────┤
  │                  │                     │ UPDATE submission        │
  │                  │                     │ publishToUser(userId)    │
  │                  │                     ├──────────────────────────┐
  │                  │                     │                          │
  │◄─────────────────┼─────────────────────┼── hint_ready (user room) │
```

- `hint_ready` goes only to `user:<userId>`, not to the stream room.
- It is not persisted as a `StreamEvent`, so it is not replayed on reconnect. The hint text itself is stored in `Submission.aiHint`; a fresh snapshot can supply it.
- Client reducer requires `state.mySubmission` to exist and `payload.submissionId` to match. If the hint arrives before the submit response is applied, it is dropped. With the static fallback (no Gemini key), the worker can finish quickly enough for this race to be plausible.
- See [`09_AI_AND_ASYNC_JOBS.md`](09_AI_AND_ASYNC_JOBS.md) for the full worker path.

### 7.3 Solution reveal — a confirmed live bug

Server:

```text
POST /api/challenges/:streamId/reveal-solution
  → HSET session:<id> solution_code <code>
  → publishStreamEvent(streamId, "solution_reveal", { code })
  → stored in Postgres and Redis replay
  → emitted to stream room
```

Client:

```text
useSocket eventTypes = [
  session_snapshot, challenge_start, challenge_end,
  submission_ack, hint_ready, leaderboard_update,
  viewer_count_update, stream_end, chat_message,
  event_replay, stream_reaction
]
```

`solution_reveal` is **missing** from that list, even though `useStreamState` has a `SOLUTION_REVEAL` case. Live viewers therefore do not see the reveal until they reconnect or reload and receive a new snapshot with `solutionCode`.

This is an integration bug, not a design choice. The reducer and server are ready; the listener list is not.

---

## 8. Reactions and ping

### 8.1 Reaction, working path

```text
Viewer clicks emoji
  → addReactionParticle(emoji)          // local animation
  → emit("send_reaction", { emoji })
  → WS server:
       validate emoji is a non-empty string
       emoji = emoji.slice(0, 8)
       io.to(stream room).emit("stream_reaction", { id, emoji, userId, timestamp })
  → sender also receives the broadcast
  → StreamPage adds a second particle
```

So reactions work, but the sender sees their own reaction twice (once locally, once from the echo). There is no rate limit, no live check, and no persistence.

### 8.2 Reaction, broken REST path

`POST /api/streams/:streamId/reaction` calls `getIO()` inside the API process. The `getIO()` import exists, but `io` was never initialized in that process, so it throws. The route catches the error silently and still returns `{ success: true }`.

**Result:** the endpoint reports success while broadcasting nothing. The UI does not use this route, so the visible reaction feature works through WebSocket. Do not treat the REST endpoint as functional.

### 8.3 Ping

```text
client emits "ping_client"
server emits "pong_server" { serverTime }
```

The client never sends `ping_client`, and `useSocket` never listens for `pong_server`. It is unused code.

---

## 9. Reconnect and replay semantics

### 9.1 Client lifecycle

```text
connect                → connected = true, reconnecting = false
disconnect (not local) → connected = false, reconnecting = true
reconnect_attempt      → reconnecting = true
reconnect              → emit "reconnect_request" {}
connect_error          → log only
```

Socket.IO also calls the connection handler again after a successful reconnect. The server sends a fresh snapshot and replay every time, so the explicit `reconnect_request` is mostly redundant.

Caveat: `socket.on('reconnect')` is a **Manager** event in socket.io-client v4. Listening on the socket instance may never fire. This does not break recovery because the server already sends a snapshot on every new connection.

### 9.2 What the client does with replayed events

`EVENT_REPLAY` only rebuilds chat:

```text
for each event with seq > lastSeq:
  if chat_message → append
lastSeq = max seq
```

It does **not** rebuild challenge state from replayed `challenge_start`, `challenge_end`, or `solution_reveal`. It relies on `session_snapshot` for that.

### 9.3 Duplicate-chat bug on reconnect

```text
First connect
  snapshot.seq = 0            → lastSeq = 0
  replay chats seq 1..20      → append 20, lastSeq = 20

Reconnect
  snapshot.seq = 0            → lastSeq reset to 0   ← key problem
  replay chats seq 1..20      → all pass seq > 0
                              → appended again
```

Because `SESSION_SNAPSHOT` assigns `lastSeq: seq` (not `max(state.lastSeq, seq)`) and the snapshot's `seq` is always `0` from `session.seq`, replayed chat can be appended twice after a reconnect. React then sees duplicate message keys.

### 9.4 Late join

A viewer who joins mid-stream gets:

1. The current snapshot, including the active challenge and their own prior submission.
2. Up to ~100 recent persisted events.

They do not get old reactions, old viewer counts, or old hints. If the solution was revealed before they joined, the snapshot includes `solutionCode`.

### 9.5 Seeded data is not in Redis

The seed creates `ACTIVE` challenge sessions directly in Postgres and `LIVE` streams with `hlsUrl = null`. It never writes `session:<streamId>` hashes or `current_challenge_session_id`.

Therefore, on a freshly seeded database:

- The live stream page has no HLS URL.
- The active challenge does not appear in the snapshot.
- Viewer counts start from zero on first connect.

The challenge becomes visible only after an instructor triggers one through the API, which writes the Redis session key.

---

## 10. Viewer count and reconciliation

### 10.1 Normal path

```text
connect    → HINCRBY session:<id> viewer_count +1
           → broadcast count
           → if count > peakViewers: UPDATE streams
disconnect → HINCRBY -1
           → clamp stored value to 0 if negative
           → broadcast max(0, next)
```

### 10.2 Reconciliation

Every 30 seconds the WS server:

```text
SELECT id FROM streams WHERE status = 'LIVE'
for each live stream:
  sockets = io.in(`stream:<id>`).fetchSockets()
  HSET session:<id> viewer_count = sockets.length
  broadcast viewer_count_update
  UPDATE peakViewers if higher
```

This heals ghost counts after a crash, but it has limits:

- It only runs for streams whose database status is `LIVE`.
- It counts **sockets**, so one person with three tabs counts three times.
- It includes the instructor if the instructor has the page open.
- A viewer who stays connected after `stream_end` is still counted until they disconnect; the periodic job stops because the stream is no longer `LIVE`.
- `fetchSockets()` with the Redis adapter returns sockets across all WS instances, which is the correct behavior for a scaled deployment.

### 10.3 Peak viewers

`peakViewers` is updated with `UPDATE … WHERE peakViewers < count`. It is a high-water mark and never decreases. It is used by Creator Studio analytics.

---

## 11. Failure modes

| Symptom | Where to look | Verified cause |
|---|---|---|
| Socket connects then closes immediately | Server log / handshake | Missing `streamId` query parameter |
| `connect_error: Authentication required` | Browser console | No access token in localStorage |
| `connect_error: Invalid token` | Browser console | Expired/invalid JWT; WS has no refresh path |
| Events not arriving but REST works | Caddy `/socket.io/*` route | Proxy not forwarding upgrade to `ws:3001` |
| Viewer count drifts | Redis `session:<id>` | Multiple tabs, crash before decrement, or reconciliation lag |
| Chat duplicates after reconnect | Reducer state | Snapshot resets `lastSeq` to `0` |
| Solution reveal invisible live | `useSocket` listener list | `solution_reveal` not registered |
| Reaction REST call returns 200 but nothing happens | API process | `getIO()` throws; error swallowed |
| Hint never appears | `hint_ready` timing | Arrived before `mySubmission` was set, or socket not in `user:<id>` |
| Challenge missing after joining | Redis session hash | Session not triggered through API (e.g. seeded data) |
| Old challenge solution appears on a new challenge | Redis `solution_code` | Not cleared on trigger/end |

---

## 12. Common confusions

### "Is Socket.IO served by the API?"

No. It is a separate process on port `3001`. In development the Vite proxy forwards `/socket.io`; in production Caddy forwards it to `ws:3001`.

### "Does the API broadcast with `io.emit()`?"

It must not. The API has no `io`. It publishes through Redis, and the WS process's adapter delivers to sockets. The one route that still calls `getIO()` is broken.

### "Is `seq` the event's database ID?"

No. It is a per-stream counter in Redis. The database also stores it, but the primary key is a UUID.

### "Does the snapshot contain the latest `seq`?"

No. It reads `session.seq`, which stays `"0"`. The real counter is `stream:<id>:seq`.

### "Are hints broadcast to the whole class?"

No. They go to the submitter's `user:<id>` room. Other viewers never see them.

### "Is chat ephemeral?"

No. Every chat message is a `StreamEvent` row, so it survives Redis trimming and appears in VOD replay.

### "Are reactions persisted?"

No. They are fire-and-forget. They are not in Postgres, Redis replay, or VOD.

### "Does the server close a challenge when the timer hits zero?"

No. The browser disables buttons; the server keeps accepting submissions while the session is `ACTIVE`.

### "Does the server send `submission_ack` or `leaderboard_update`?"

No. Both names appear in the client listener list, but no server code emits them. Submission results come from the HTTP response, and leaderboards are fetched over REST.

### "Can a viewer join any stream?"

Yes, if authenticated. The socket handshake does not check stream existence, course ownership, or enrollment.

---

## 13. Key takeaways

1. REST and WebSockets run in separate processes; Redis connects them.
2. Authentication is a JWT at handshake time only; there is no ongoing authorization.
3. Two rooms exist: `stream:<id>` for broadcasts and `user:<id>` for 1:1 hints.
4. Persisted events are challenge start/end, solution reveal, stream end, and chat. Everything else is ephemeral.
5. Replay is a Redis ring of ~100 events and is used only for chat by the client.
6. The snapshot is the source of truth for challenge and submission state, but its `seq` is stale.
7. `solution_reveal` is emitted but not listened to — a confirmed bug.
8. The REST reaction route is a no-op; the WebSocket reaction path works.
9. Viewer counts are socket counts, reconciled every 30 seconds for live streams.
10. There is no WebSocket rate limiting, no chat rate limit, and no stream-level access check.

---

## 14. Hinglish recap

DevCast me do server hain: API `3000` par aur Socket.IO `3001` par. Browser JWT ke saath WS se judta hai, phir `stream:<id>` room me sab broadcast milta hai aur `user:<id>` room me sirf apne AI hints. Connect hote hi server snapshot bhejta hai (HLS URL, active challenge, apni submission) aur Redis se last ~100 events replay karta hai. Chat aur challenge events Postgres me save hote hain, reactions aur viewer count save nahi hote. Reconnect par snapshot phir aata hai, lekin snapshot ka `seq` hamesha `0` jaisa purana hota hai, isliye chat duplicate ho sakti hai. Solution reveal server bhejta hai par client sunta hi nahi — yeh bug hai. REST reaction route bhi kuch nahi karta; asli reactions WebSocket se chalte hain.

---

## 15. Sources

- [`server/src/ws-server.ts`](../../server/src/ws-server.ts)
- [`server/src/lib/socket.ts`](../../server/src/lib/socket.ts)
- [`server/src/lib/redis.ts`](../../server/src/lib/redis.ts)
- [`server/src/api-server.ts`](../../server/src/api-server.ts)
- [`server/src/routes/streams.ts`](../../server/src/routes/streams.ts)
- [`server/src/routes/challenges.ts`](../../server/src/routes/challenges.ts)
- [`server/src/middleware/rateLimit.ts`](../../server/src/middleware/rateLimit.ts)
- [`client/src/hooks/useSocket.ts`](../../client/src/hooks/useSocket.ts)
- [`client/src/hooks/useStreamState.ts`](../../client/src/hooks/useStreamState.ts)
- [`client/src/pages/StreamPage.tsx`](../../client/src/pages/StreamPage.tsx)
- [`Caddyfile`](../../Caddyfile)
- [`client/vite.config.ts`](../../client/vite.config.ts)

---

**Previous:** [`06_LIVE_VIDEO_PIPELINE.md`](06_LIVE_VIDEO_PIPELINE.md) · **Next:** [`08_CODE_EXECUTION_SANDBOX.md`](08_CODE_EXECUTION_SANDBOX.md)
