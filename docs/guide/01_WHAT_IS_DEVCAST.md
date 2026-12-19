# 01 — What Is DevCast?

> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602`
> **Read this after:** [`00_START_HERE.md`](00_START_HERE.md)

---

## 1. What is it?

DevCast is a **live developer-education platform**. It combines four products in one:

1. **Live video classroom** — an instructor broadcasts from OBS over RTMP; viewers watch HLS.
2. **Real-time challenge room** — the instructor launches a coding problem; every viewer sees it at the same time.
3. **In-browser coding workspace** — Monaco editor, Run, Submit, test results, AI hint.
4. **Creator analytics** — the instructor gets a studio with stream history, peak viewers, challenge solve rates, and a live monitor.

It is **not** a general video host, a MOOC catalogue, or a competitive-programming judge at scale. It is a focused MVP for one instructor teaching a live room.

---

## 2. Why does it exist?

Normal live coding streams have a gap:

```text
Instructor explains a problem
        │
        ▼
Viewer watches passively  ──►  "I think I understood..."
        │
        ▼
No way to practise immediately
```

DevCast closes the loop:

```text
Instructor triggers challenge
        │
        ▼
Viewer writes code in the same page
        │
        ▼
Code runs in a sandbox  ──►  Test results
        │
        ▼
Submit  ──►  Leaderboard  ──►  AI hint while waiting
```

The intended value is **learning by doing during the stream**, not after it.

---

## 3. Who uses it?

| Actor | What they do | Where in the product |
|---|---|---|
| **Instructor** | Creates a course/topic, creates a stream, goes live, triggers challenges, reveals solutions, ends the stream | `/studio`, `/stream/:id`, `/settings` |
| **Viewer / learner** | Joins a live room, watches, chats, runs/submits code, sees results and hints | `/live`, `/stream/:id`, `/challenges`, `/leaderboards` |
| **OBS / broadcaster** | Pushes RTMP video with a secret stream key | External, not part of the SPA |
| **Operator** | Runs Docker, Caddy, Postgres, Redis, the media server, and the sandbox host | Deployment files |

Roles are stored in the database as `INSTRUCTOR` or `VIEWER` (`Role` enum in the Prisma schema).

### Important role fact

Registration accepts a `role` from the client (`server/src/routes/auth.ts`, `registerSchema`). A person can register directly as `INSTRUCTOR`; there is no invite or admin approval. This is acceptable for a demo, but it is a product/security limitation.

---

## 4. The full user journey

### 4.1 Instructor journey

```text
1. Register / log in
   └─ POST /api/auth/register or /api/auth/login

2. Create or reuse a course ("topic")
   └─ POST /api/courses  (INSTRUCTOR only)

3. Create a stream under the course
   └─ POST /api/streams  (returns a 64-hex streamKey)

4. Open the stream room and press "Go Live"
   └─ PATCH /api/streams/:id/go-live  (sets status LIVE + hlsUrl)

5. In OBS, set server rtmp://<host>:1935/live and the stream key
   └─ Nginx calls POST /api/streams/rtmp/auth before accepting

6. Trigger a challenge from the course's challenge list
   └─ POST /api/challenges/:streamId/trigger

7. Watch submissions, end the challenge, optionally reveal a solution
   └─ POST /api/challenges/:streamId/end
   └─ POST /api/challenges/:streamId/reveal-solution

8. End the stream
   └─ PATCH /api/streams/:id/end   (or OBS disconnect → /rtmp/done)

9. After recording, the media server transcodes FLV to VOD HLS
   └─ PATCH /api/streams/by-key/:streamKey/vod-ready
```

### 4.2 Viewer journey

```text
1. Log in (the app shell is only rendered when a stored user exists)

2. Browse live/scheduled/ended sessions
   └─ GET /api/streams

3. Open /stream/:id
   └─ GET /api/streams/:id
   └─ Socket.IO connect with JWT + streamId
   └─ receive session_snapshot + event_replay

4. Watch HLS and chat
   └─ POST /api/streams/:id/chat

5. When challenge_start arrives, edit starter code in Monaco

6. Run without saving (20 per 5 minutes)
   └─ POST /api/submissions/run

7. Submit for real (5 per 5 minutes, one row per user per session)
   └─ POST /api/submissions

8. See test results immediately; wait for hint_ready over the private user room
   └─ BullMQ → Gemini → publishToUser → hint_ready

9. After the challenge closes, poll the leaderboard every 5 seconds
   └─ GET /api/submissions/leaderboard/:challengeSessionId
```

---

## 5. What actually works (verified in code)

| Capability | Evidence | Notes |
|---|---|---|
| Email/password auth with JWT + refresh rotation | `server/src/routes/auth.ts` | Access token 15 min, refresh 7 days, refresh JTIs in Redis |
| Role-based access (`INSTRUCTOR`, `VIEWER`) | `server/src/middleware/auth.ts` | `requireRole`, `requireStreamOwner`, `requireInternalSecret` |
| Course and stream creation | `server/src/routes/courses.ts`, `streams.ts` | One live stream per instructor is enforced |
| RTMP publish authentication | `POST /api/streams/rtmp/auth` | Stream key is the credential; no JWT |
| Automatic stream end when OBS disconnects | `POST /api/streams/rtmp/done` | Only if the stream is still `LIVE` |
| Native HLS packaging | `media-server/nginx.conf`, `nginx.prod.conf` | 1 s fragments, 4 s playlist |
| HLS playback | `client/src/components/VideoPlayer.tsx` | HLS.js; native HLS fallback for Safari |
| Live chat | `POST /api/streams/:id/chat` → Redis emitter | Persisted as a `StreamEvent` |
| Ephemeral reactions | Socket.IO `send_reaction` | API reaction route is effectively a no-op; see `07` |
| Synchronized challenge launch | `challenge_start` event + Redis state | Snapshot gives late joiners the active challenge |
| In-browser editor | `client/src/components/CodeEditor.tsx` | Monaco |
| Run code without saving | `POST /api/submissions/run` | Rate-limited separately |
| Final submission + grading | `POST /api/submissions` | Upsert; one submission per user per session |
| Sandboxed execution | `sandbox/src/index.ts`, `runner.ts` | Docker CLI siblings, 3 languages only |
| AI hint | `server/src/services/ai-worker.ts` | BullMQ + Gemini, static fallback |
| AI test-case generation | `POST /api/challenges/generate-testcases` | Gemini, template fallback |
| Leaderboards | `GET /api/submissions/leaderboard/:sessionId`, `GET /api/leaderboard/global` | Derived from submissions, not `LeaderboardEntry` |
| Creator studio | `server/src/routes/studio.ts` | Overview, stream history, per-stream detail |
| VOD recording + transcoding | `media-server/vod_process.sh` | Production path; development script is not shipped |
| VOD event replay | `GET /api/streams/:id/events`, `RESET_AND_REPLAY` | First 200 events by default |

---

## 6. What is claimed but not proven here

The README says the platform achieves **~2.5–3.5 seconds end-to-end latency** by tuning keyframes, HLS fragments, and playback catch-up.

What the code actually shows:

- `hls_fragment 1s`
- `hls_playlist_length 4s`
- `hls_sync 100ms`
- HLS.js `lowLatencyMode: true`
- `liveSyncDurationCount: 2`
- `maxLiveSyncPlaybackRate: 1.15`

Those are plausible low-latency settings. But:

- There is **no benchmark script** in the repository.
- There is **no measured latency result** checked in.
- The guide author did **not** run a stream.
- HLS latency depends on encoder keyframe interval, network, player buffer, and playlist length. A config alone cannot guarantee a number.

**Correct statement:** "The project is configured for low-latency HLS, with 1-second fragments and a 4-second playlist. The README claims 2.5–3.5 s, but that figure is not independently verified in this guide."

Other README claims to treat carefully:

- "audio-reactive indicators" — the landing simulator is visual only.
- "real-time leaderboards" — the stream page polls every 5 seconds; there is no server push for leaderboard changes.
- "isolated microservice" — the sandbox is a service, but it spawns sibling containers through the host Docker socket. It is not a microVM boundary.
- "Cloudinary-optimized thumbnails" — true only when Cloudinary is configured; otherwise local uploads or seed URLs are used.
- "Dual Theme" — the sidebar has a theme toggle, but the settings page preferences are mostly placeholders.

---

## 7. Product scope: what it is not

| Not this | Why it matters |
|---|---|
| A multi-tenant SaaS | One instructor can be live at a time in practice; no organisation model |
| A video CDN | One Nginx host writes local HLS files; no edge distribution |
| A WebRTC sub-second system | It uses HLS, which is segment-based |
| A hardened code judge | Static filters + Docker containers, not a microVM or gVisor sandbox |
| An autoscaled queue system | AI worker runs inside the API process; sandbox runs synchronously per request |
| A complete LMS | No assignments, grading periods, enrolments, or payments |
| A test-covered codebase | No test files; CI only type-checks/builds |

---

## 8. A real end-to-end story (timeline)

This is one plausible sequence assembled from the actual routes and events.

```text
T+0.0s   Instructor opens /stream/<id> and clicks Go Live
         PATCH /api/streams/<id>/go-live
         DB: status=LIVE, startedAt=now, hlsUrl=<value>
         Redis: session:<id> = {status:"live", hls_url, viewer_count:"0", seq:"0", instructor_id}

T+0.2s   OBS starts publishing rtmp://host:1935/live with streamKey
         Nginx → POST /api/streams/rtmp/auth (name=streamKey)
         API → DB lookup streamKey; status not ENDED; no other LIVE stream for instructor
         API responds 200 → Nginx accepts
         Nginx writes /var/hls/live/<streamKey>.m3u8 + .ts fragments

T+1.0s   Viewer opens /stream/<id>
         GET /api/streams/<id> → hlsUrl
         Socket.IO connects to ws://...:3001?streamId=<id> with JWT
         WS verifies JWT, joins room stream:<id> and user:<userId>
         Redis HINCRBY viewer_count 1
         WS emits session_snapshot + event_replay + viewer_count_update

T+3.0s   VideoPlayer loads <hlsUrl> with HLS.js
         Browser fetches playlist and segments (Caddy /hls in production)

T+10.0s  Instructor triggers challenge
         POST /api/challenges/<streamId>/trigger {challengeId, durationSeconds}
         DB: ChallengeSession ACTIVE; old ACTIVE sessions CLOSED
         Redis: current_challenge_session_id, challenge_started_at
         publishStreamEvent("challenge_start", {...})
           → Postgres stream_events row
           → Redis ZSET stream:<id>:events
           → Redis emitter → all WS nodes → room stream:<id>

T+10.1s  Every viewer's reducer sets currentChallenge; timer starts from server timestamp

T+40.0s  Viewer clicks Run
         POST /api/submissions/run
         API preflight → sandbox POST /execute
         Sandbox preflight → docker run gcc/python/node
         Results return; nothing saved

T+55.0s  Viewer clicks Submit
         POST /api/submissions
         Same sandbox run; Submission upsert; status EXECUTED
         enqueueAIEvaluation(...) → BullMQ Redis queue
         HTTP 202 with testResults

T+55.2s  API process's BullMQ worker picks the job
         Gemini call (or static fallback) → DB aiHint/aiScore/status=AI_EVALUATED
         publishToUser(userId, "hint_ready", ...)
         Viewer's private room receives hint_ready; panel updates

T+130s   Challenge timer expires on the client; instructor ends it
         POST /api/challenges/<streamId>/end
         DB: CLOSED; Redis challenge keys deleted; challenge_end event

T+180s   Instructor ends stream / OBS disconnects
         DB: ENDED; Redis session deleted; stream_end event
```

Two things this story deliberately does **not** claim:

- That every event arrives instantly. Socket.IO + Redis adds network and process hops.
- That the AI hint always comes from Gemini. Without an API key, or after repeated failures, it is a static hint.

---

## 9. Common confusions

### "Is DevCast one server or many?"

Many processes: API, WS, sandbox, media server, Postgres, Redis, client, Caddy. In development they are Compose services; in production they are also Compose services behind Caddy.

### "Is the challenge the same as the challenge session?"

No. A `Challenge` is a reusable problem definition. A `ChallengeSession` is one timed run of that problem inside one stream. Submissions point to the session, not the definition.

### "Does the viewer's code run in the browser?"

No. Monaco only edits text. Execution happens on the server through the sandbox service.

### "Does the API send video?"

No. The API only stores and returns the HLS URL. Nginx writes segments; Caddy serves them in production.

### "Is Redis the database?"

No. Redis holds live session state, recent events, rate-limit counters, refresh-token markers, and BullMQ data. PostgreSQL is the durable source of truth.

### "Does the leaderboard update live?"

The stream page polls every 5 seconds. There is a `leaderboard_update` string in the client listener list, but no code publishes that event.

### "Is the sandbox a container per submission?"

It is a **service** container that runs `docker` commands against the host Docker socket, creating short-lived sibling containers. The service itself is long-lived.

---

## 10. Key takeaways

1. DevCast is a **live class + coding lab**, not a generic video site.
2. The durable record is PostgreSQL; Redis makes the live experience fast.
3. Video and application data travel on different paths.
4. Most "live" behaviour is **event fan-out through Redis**, not direct process-to-process calls.
5. The product is an MVP: several UI features are placeholders, and the README overstates some guarantees.
6. The most honest way to describe it is: **a working architecture prototype with real integrations and known rough edges**.

---

## 11. Hinglish recap

DevCast ka matlab: **live class ke saath turant coding practice**. Instructor OBS se stream karta hai; Nginx video ko HLS chunks me todta hai; viewer browser me dekhta hai. Challenge aane par sabko Socket.IO event milta hai. Code browser me nahi, alag sandbox service me chalta hai. Result turant aata hai, AI hint background me aata hai. Postgres permanent data rakhta hai, Redis live state rakhta hai. README ka latency number claim hai, proof nahi.

---

## 12. Sources

- [`README.md`](../../README.md)
- [`server/src/routes/auth.ts`](../../server/src/routes/auth.ts)
- [`server/src/routes/streams.ts`](../../server/src/routes/streams.ts)
- [`server/src/routes/challenges.ts`](../../server/src/routes/challenges.ts)
- [`server/src/routes/submissions.ts`](../../server/src/routes/submissions.ts)
- [`server/src/services/ai-worker.ts`](../../server/src/services/ai-worker.ts)
- [`server/src/lib/socket.ts`](../../server/src/lib/socket.ts)
- [`client/src/App.tsx`](../../client/src/App.tsx)
- [`client/src/pages/StreamPage.tsx`](../../client/src/pages/StreamPage.tsx)
- [`media-server/nginx.conf`](../../media-server/nginx.conf)
- [`\.github/workflows/ci.yml`](../../.github/workflows/ci.yml)

---

**Previous:** [`00_START_HERE.md`](00_START_HERE.md) · **Next:** [`02_ARCHITECTURE_OVERVIEW.md`](02_ARCHITECTURE_OVERVIEW.md)
