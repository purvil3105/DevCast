# 11 — Data Model and Storage

> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602`
> **Read this after:** [`05_REQUEST_AND_DATA_FLOW.md`](05_REQUEST_AND_DATA_FLOW.md)
> **Scope:** static schema and code reading only. No database was queried, no migration was run, and no storage benchmark was performed.

This file explains what DevCast stores, where each piece lives, how records relate, and which parts of the schema are actually used.

---

## 1. Storage at a glance

```text
┌──────────────────────────────────────────────────────────────┐
│ PostgreSQL 16                                                │
│                                                              │
│ users, courses, streams, stream_events,                      │
│ challenges, challenge_sessions, submissions,                 │
│ leaderboard_entries                                          │
│                                                              │
│ durable source of truth for accounts, content, grading       │
└──────────────────────────────────────────────────────────────┘

┌──────────────────────────────────────────────────────────────┐
│ Redis 7                                                      │
│                                                              │
│ session:<streamId>          live state hash                  │
│ stream:<id>:seq             event counter                    │
│ stream:<id>:events          last ~100 event JSON             │
│ refresh:<userId>:<jti>      refresh-token allowlist          │
│ ratelimit:*                 counters + TTL                   │
│ bull:ai-evaluation:*        BullMQ queue/jobs                │
│ Socket.IO adapter channels  pub/sub                          │
└──────────────────────────────────────────────────────────────┘

┌──────────────────────────────────────────────────────────────┐
│ Disk                                                         │
│                                                              │
│ /var/hls/live/              live HLS playlists + segments    │
│ /var/hls/recordings/        raw FLV recordings               │
│ /var/hls/vod/<key>/         transcoded VOD                   │
│ /opt/devcast/data/postgres  database volume                  │
│ /opt/devcast/data/redis     Redis AOF volume                 │
│ /opt/devcast/data/sandbox-tmp  host-backed sandbox /tmp      │
└──────────────────────────────────────────────────────────────┘

┌──────────────────────────────────────────────────────────────┐
│ Cloudinary (optional)                                        │
│ stream thumbnails: devcast/thumbnails, 1280×720 limit        │
└──────────────────────────────────────────────────────────────┘

┌──────────────────────────────────────────────────────────────┐
│ Browser                                                      │
│ localStorage: devcast_token, devcast_refresh_token,          │
│               devcast_user                                   │
│ memory: HLS buffers, Monaco model, React state               │
└──────────────────────────────────────────────────────────────┘
```

---

## 2. Entity-relationship diagram

```text
┌──────────────────────┐
│ User                 │
│ id (uuid, PK)        │
│ email (unique)       │
│ password (bcrypt)    │
│ displayName          │
│ role                 │
│ createdAt            │
└───────┬──────────────┘
        │ 1
        │
        │ N
┌───────▼──────────────┐          ┌──────────────────────┐
│ Course               │ 1      N │ Stream               │
│ id (uuid, PK)        ├─────────►│ id (uuid, PK)        │
│ instructorId ────────┘          │ courseId             │
│ title                           │ title                │
│ slug (unique)                   │ streamKey (unique)   │
│ createdAt                       │ hlsUrl               │
└───────┬──────────────┘          │ vodUrl               │
        │ 1                       │ thumbnailUrl         │
        │                         │ status               │
        │ N                       │ startedAt / endedAt  │
┌───────▼──────────────┐          │ peakViewers          │
│ Challenge            │          └───────┬──────────────┘
│ id (uuid, PK)        │                  │ 1
│ courseId             │                  │
│ title                │                  │ N
│ description          │          ┌───────▼──────────────┐
│ language             │          │ StreamEvent          │
│ starterCode          │          │ id (uuid, PK)        │
│ config (JSON)        │          │ streamId             │
│ staticHints (JSON)   │          │ type (string)        │
│ createdAt            │          │ seq (int)            │
└───────┬──────────────┘          │ payload (JSON)       │
        │ 1                       │ serverTime           │
        │                         └──────────────────────┘
        │ N
┌───────▼────────────────────┐
│ ChallengeSession           │
│ id (uuid, PK)              │
│ streamId ──────────────────┼──► Stream
│ challengeId ───────────────┼──► Challenge
│ startedAt                  │
│ endedAt                    │
│ status (ACTIVE/CLOSED)     │
│ durationSeconds            │
└───────┬────────────────────┘
        │ 1
        │
        │ N
┌───────▼────────────────────┐        ┌──────────────────────┐
│ Submission                 │        │ LeaderboardEntry     │
│ id (uuid, PK)              │        │ challengeSessionId   │
│ challengeSessionId ────────┼───────►│ userId               │
│ userId ────────────────────┼──► User│ score, rank          │
│ code                       │        │ submittedAt          │
│ language                   │        │ PK (session, user)   │
│ testResults (JSON)         │        │ UNUSED by app code   │
│ executionTimeMs            │        └──────────────────────┘
│ aiHint / aiScore           │
│ aiEvaluatedAt              │
│ status                     │
│ submittedAt                │
│ UNIQUE (session, user)     │
└────────────────────────────┘
```

Notes:

- `StreamEvent` is the only relation with an explicit `onDelete: Cascade`.
- `LeaderboardEntry` is defined but never written by application code.
- `Challenge` is linked to a `Course`, not directly to a `Stream`. The link to a stream exists only through `ChallengeSession`.

---

## 3. Model-by-model reference

### 3.1 `User`

| Column | Type | Notes |
|---|---|---|
| `id` | UUID PK | `@default(uuid())` |
| `email` | string, unique | lowercased and trimmed by Zod before insert |
| `password` | string | bcrypt hash; app uses cost 12, seed uses cost 10 |
| `displayName` | string | shown in chat and leaderboards |
| `role` | enum `Role` | `INSTRUCTOR` or `VIEWER`; chosen at registration |
| `created_at` | timestamp | default now |

Relations: courses taught, submissions, leaderboard entries.

There is no `updatedAt`, no email-verification flag, no last-login timestamp, and no disabled/deleted flag.

### 3.2 `Course`

| Column | Type | Notes |
|---|---|---|
| `id` | UUID PK | |
| `instructor_id` | UUID FK → User | indexed |
| `title` | string | |
| `slug` | string, unique | not generated by the API; seed supplies it |
| `created_at` | timestamp | |

Relations: instructor, streams, challenges.

### 3.3 `Stream`

| Column | Type | Notes |
|---|---|---|
| `id` | UUID PK | |
| `course_id` | UUID FK → Course | indexed |
| `title` | string | |
| `stream_key` | string, unique | 32 random bytes → 64 hex chars |
| `hls_url` | string? | supplied by the client on Go Live |
| `vod_url` | string? | set by the VOD callback |
| `thumbnail_url` | string? | Cloudinary or local upload URL |
| `status` | enum `StreamStatus` | `SCHEDULED`, `LIVE`, `ENDED`; indexed |
| `started_at` | timestamp? | set by Go Live |
| `ended_at` | timestamp? | set by End Stream or RTMP done |
| `peak_viewers` | int | high-water mark |

The stream key is both the RTMP publish credential and the HLS filename. It is never rotated.

### 3.4 `StreamEvent`

| Column | Type | Notes |
|---|---|---|
| `id` | UUID PK | |
| `stream_id` | UUID FK → Stream | cascade delete |
| `type` | string | no enum; values are conventions |
| `seq` | int | per-stream counter from Redis |
| `payload` | JSON | event body |
| `server_time` | timestamp | epoch ms converted to `Date` |

Index: `(stream_id, seq)`. There is **no unique constraint** on `(stream_id, seq)`, so duplicate sequence numbers are possible if the same event is published twice.

Stored types in practice: `challenge_start`, `challenge_end`, `solution_reveal`, `stream_end`, `chat_message`. Ephemeral events are not stored.

### 3.5 `Challenge`

| Column | Type | Notes |
|---|---|---|
| `id` | UUID PK | |
| `course_id` | UUID FK → Course | indexed |
| `title` | string | |
| `description` | string | |
| `language` | varchar(20) | free text; `typescript` appears in seed but is unsupported |
| `starter_code` | string? | |
| `config` | JSON | expected `{ test_cases, time_limit_ms?, memory_limit_mb? }` |
| `static_hints` | JSON? | array of strings |
| `created_at` | timestamp | |

`config` is not validated by the database or a Zod schema at creation. Routes cast it to a TypeScript interface and assume `test_cases` is an array. A malformed config can crash grading or produce misleading results.

### 3.6 `ChallengeSession`

| Column | Type | Notes |
|---|---|---|
| `id` | UUID PK | |
| `stream_id` | UUID FK → Stream | indexed |
| `challenge_id` | UUID FK → Challenge | indexed |
| `started_at` | timestamp | default now |
| `ended_at` | timestamp? | |
| `status` | enum `ChallengeSessionStatus` | `ACTIVE` / `CLOSED` |
| `duration_seconds` | int | default 120; no positivity check |

There is no database constraint that a stream can have only one `ACTIVE` session. The trigger route closes old sessions and creates a new one, but two concurrent triggers could interleave. The 1-per-minute rate limit reduces the chance but is not a transactional guarantee.

There is also no constraint that the challenge belongs to the stream's course.

### 3.7 `Submission`

| Column | Type | Notes |
|---|---|---|
| `id` | UUID PK | |
| `challenge_session_id` | UUID FK | |
| `user_id` | UUID FK → User | |
| `code` | string | full source code |
| `language` | varchar(20) | client-supplied; not checked against challenge |
| `test_results` | JSON? | `{ passed, total, cases[], error? }` |
| `execution_time_ms` | int? | |
| `ai_hint` | string? | |
| `ai_score` | Decimal(3,2)? | normalized 0.00–1.00 |
| `ai_evaluated_at` | timestamp? | |
| `status` | enum | `PENDING`, `EXECUTED`, `AI_EVALUATED`, `ERROR` |
| `submitted_at` | timestamp | default now |

Unique: `(challenge_session_id, user_id)`. One final submission per user per session; a re-submit updates the row.

Index coverage:

- The composite unique index is `(challenge_session_id, user_id)`, so leaderboard queries by session are covered.
- There is **no index whose first column is `user_id`**. `GET /submissions/my` filters by `userId` and could scan the table as it grows.

### 3.8 `LeaderboardEntry`

| Column | Type |
|---|---|
| `challenge_session_id` | UUID, part of composite PK |
| `user_id` | UUID, part of composite PK |
| `score` | int |
| `rank` | int? |
| `submitted_at` | timestamp? |

This table is **dead schema**: nothing in `server/src` reads or writes it. The seed deletes rows before reseeding, but never inserts. Leaderboards are computed on demand from `Submission`.

### 3.9 Enums

| Enum | Values | Database mapping |
|---|---|---|
| `Role` | `INSTRUCTOR`, `VIEWER` | `instructor`, `viewer` |
| `StreamStatus` | `SCHEDULED`, `LIVE`, `ENDED` | lowercase |
| `ChallengeSessionStatus` | `ACTIVE`, `CLOSED` | lowercase |
| `SubmissionStatus` | `PENDING`, `EXECUTED`, `AI_EVALUATED`, `ERROR` | lowercase |

Prisma maps the enum labels to lowercase strings. The API usually compares against uppercase Prisma enum values; raw SQL would need the lowercase form.

---

## 4. Redis keys in detail

### 4.1 `session:<streamId>` (hash)

Created by `PATCH /streams/:id/go-live`, deleted by End Stream and RTMP done.

| Field | Written by | Meaning |
|---|---|---|
| `status` | go-live | `"live"` |
| `hls_url` | go-live | playback URL |
| `viewer_count` | socket connect/disconnect/reconciler | socket count |
| `instructor_id` | go-live | owner |
| `seq` | go-live | initialized `"0"` and never updated |
| `current_challenge_session_id` | challenge trigger | active session |
| `challenge_started_at` | challenge trigger | epoch ms |
| `solution_code` | reveal-solution | last revealed code |

The hash is removed on stream end. `stream:<id>:seq` and `stream:<id>:events` are **not** removed.

### 4.2 `stream:<streamId>:seq` (string counter)

Incremented by every `publishStreamEvent()`. No TTL. One key per stream forever.

### 4.3 `stream:<streamId>:events` (sorted set)

- Member: serialized `ServerEvent`.
- Score: `serverTime` in milliseconds.
- Trimmed to roughly the newest 100 entries.
- No TTL.

Used for live reconnect replay only. VOD uses Postgres.

### 4.4 `refresh:<userId>:<jti>` (string)

- Value: `"1"`.
- TTL: `60 * 60 * 24 * 7` seconds (7 days).
- Deleted on refresh rotation, explicit logout, or password change.
- Password change uses `KEYS refresh:<userId>:*` then `DEL`; `KEYS` is blocking and should be replaced with a set/index at scale.

The JWT's own expiry comes from `REFRESH_TOKEN_EXPIRES_IN` (default `7d`), while the Redis TTL is hardcoded to 7 days. If the env value is changed, the two can diverge.

### 4.5 `ratelimit:*` (counters)

| Key | Limit | Window |
|---|---|---|
| `ratelimit:sub:<userId>:<sessionId>` | 5 | 300 s |
| `ratelimit:run:<userId>:<sessionId>` | 20 | 300 s |
| `ratelimit:hint:<userId>:<sessionId>` | 3 | 3600 s (defined, never used) |
| `ratelimit:trigger:<streamId>` | 1 | 60 s |

The implementation is fixed-window (`INCR` + `EXPIRE`), not a sliding window, so a client can burst up to twice the limit across a window boundary. If Redis errors, the limiter fails open.

### 4.6 BullMQ

Queue `ai-evaluation` with keys under `bull:ai-evaluation:*`. Completed jobs are kept for 100, failed for 500. Job payloads include student code and test cases.

### 4.7 Socket.IO adapter

The Redis adapter and emitter use pub/sub channels managed by Socket.IO. There is no application-level prefix configuration.

---

## 5. Disk and object storage

### 5.1 Live HLS

| Environment | Path |
|---|---|
| Dev media container | `/tmp/hls` |
| Production host | `/opt/devcast/data/hls/live` |
| Production Caddy | `/var/hls/live` |

Files are named by stream key: `<key>.m3u8`, `<key>-<n>.ts`. `hls_cleanup on` removes old segments during a broadcast.

### 5.2 Recordings and VOD

| Item | Dev | Production |
|---|---|---|
| Raw FLV | `/tmp/recordings` | `/var/hls/recordings` |
| VOD output | not functional by default | `/var/hls/vod/<key>/` |
| VOD playlist | — | `index.m3u8` |
| VOD segments | — | `%03d.ts` |

VOD is served by Caddy from `/var/hls/vod` with `/vod` stripped. Files persist until an operator deletes them. There is no retention policy, quota, or cleanup job.

### 5.3 Database and Redis volumes

Production Compose uses host bind mounts:

```text
/opt/devcast/data/postgres  → /var/lib/postgresql/data
/opt/devcast/data/redis     → /data
```

If those directories are lost, accounts, courses, streams, events, and submissions are lost. Redis with `appendonly yes` persists its data, but the session hashes are still ephemeral by design.

### 5.4 Thumbnails

Two paths:

```text
Cloudinary configured:
  POST /api/uploads/image
    → multer memory storage, max 5 MB
    → png/jpeg/webp/gif only
    → upload_stream to devcast/thumbnails
    → transformation width 1280, height 720, crop limit
    → secure_url saved in streams.thumbnail_url

Cloudinary not configured:
  → write to <process.cwd()>/uploads
  → return <protocol>://<host>/uploads/<filename>
  → API serves /uploads statically
```

Production does **not** mount a volume for `server/uploads`. A local-fallback thumbnail can disappear when the API container is recreated. Cloudinary is the durable path.

The upload route lets instructors upload images, but there is no virus scan or content moderation beyond MIME type and size.

---

## 6. Lifecycle walk-through

### 6.1 Create a stream

```text
POST /api/streams { title, courseId, thumbnailUrl? }
  → verify course owner
  → streamKey = crypto.randomBytes(32).toString("hex")   // 64 chars
  → INSERT streams (status = SCHEDULED)
```

### 6.2 Go live

```text
PATCH /api/streams/:id/go-live { hlsUrl }
  → verify owner
  → reject if instructor already has another LIVE stream
  → UPDATE streams
       status = LIVE
       hlsUrl = client-supplied
       startedAt = now
  → HSET session:<id>
       status=live, hls_url, viewer_count=0,
       instructor_id, seq=0
```

The database says LIVE before OBS necessarily publishes. The HLS URL may point to a playlist that does not exist yet.

### 6.3 Trigger a challenge

```text
POST /api/challenges/:streamId/trigger
  → stream must be LIVE
  → challenge must exist
  → UPDATE old ACTIVE sessions → CLOSED, endedAt = now
  → INSERT challenge_sessions (ACTIVE, durationSeconds)
  → HSET session:<id> current_challenge_session_id, challenge_started_at
  → publish challenge_start
```

### 6.4 Submit

```text
POST /api/submissions
  → session must be ACTIVE
  → sandbox grading
  → UPSERT submissions
       (challenge_session_id, user_id)
       testResults, executionTimeMs, status
       reset aiHint, aiScore on update
  → enqueue AI job
  → worker UPDATEs aiHint, aiScore, aiEvaluatedAt, status
```

### 6.5 End challenge

```text
POST /api/challenges/:streamId/end
  → close ACTIVE session
  → HDEL current_challenge_session_id, challenge_started_at
  → publish challenge_end
```

`solution_code` is not deleted here or on trigger.

### 6.6 End stream

Two paths:

```text
Instructor: PATCH /api/streams/:id/end
  → status = ENDED, endedAt = now
  → DEL session:<id>
  → publish stream_end

OBS disconnect: POST /api/streams/rtmp/done
  → only if status === LIVE
  → same database update
  → DEL session:<id>
  → publish stream_end
```

Neither path deletes `stream:<id>:seq`, `stream:<id>:events`, HLS files, or VOD files.

### 6.7 VOD ready

```text
PATCH /api/streams/by-key/:streamKey/vod-ready
  → require X-Internal-Secret
  → UPDATE streams SET vodUrl = …
```

The route is internal-only, protected by `INTERNAL_API_SECRET`.

### 6.8 Deletion

There are no delete endpoints for users, courses, streams, challenges, sessions, or submissions. The only cascade is `StreamEvent` when a stream row is deleted, and no API route deletes a stream. In practice, records are never removed except by the seed.

---

## 7. Derived data (nothing is materialized)

### 7.1 Per-session leaderboard

`GET /api/submissions/leaderboard/:challengeSessionId`:

```text
if session ACTIVE → { leaderboard: [], status: "in_progress" }

if CLOSED:
  SELECT submissions for session
  score = round(passed / total * 100)
  sort by score DESC, executionTimeMs ASC
  rank = index + 1
  displayName or email prefix
  isMe = userId === caller
```

Ties after score and time keep their database order (JavaScript sort is stable in modern engines). There is no `submittedAt` tie-break.

### 7.2 Global leaderboard

`GET /api/leaderboard/global`:

```text
SELECT submissions in CLOSED sessions
for each user:
  points              = Σ score
  challengesCompleted = count(score === 100)
  attempts            = count(submissions)
  totalMs             = Σ executionTimeMs
sort by points DESC, completed DESC, totalMs ASC
return top 50 + the caller's row
```

Computed on every request from raw submissions. No cache, no materialized view, no `LeaderboardEntry` usage.

### 7.3 Achievements

Computed **client-side** from `/submissions/my` summary:

| Badge | Rule |
|---|---|
| First Steps | at least 1 attempt |
| Problem Solver | at least 1 fully completed challenge |
| Sharpshooter | at least 1 perfect score |
| Persistent | at least 5 attempts |
| Polyglot | 2+ languages |
| Speed Demon | fastest run < 100 ms |

No achievement table, no server-side award event.

### 7.4 Difficulty

`difficultyFromTests(config)` maps the number of test cases to Easy/Medium/Hard. It is a UI heuristic, not a property of the challenge.

### 7.5 Studio statistics

Creator Studio computes totals (streams, views, submissions, solve rates) by querying submissions and sessions. These are read-time aggregations, not precomputed counters. They can become expensive as data grows.

---

## 8. Seed data and the destructive development loop

`server/prisma/seed.ts` starts by deleting, in FK-safe order:

```text
leaderboard_entries
submissions
stream_events
challenge_sessions
challenges
streams
courses
users
```

Then it creates:

| Item | Count | Notes |
|---|---|---|
| Users | 7 | 1 instructor + 6 viewers, all password `password123` |
| Courses | 3 | React, DSA Python, TypeScript |
| Challenges | 7 | 2 are `typescript` (unsupported by the runner) |
| Streams | 8 | 2 LIVE, 3 SCHEDULED, 3 ENDED |
| Challenge sessions | 7 | 5 CLOSED, 2 ACTIVE |
| Submissions | 23 | placed across the 5 closed sessions |

### 8.1 The seeded challenges are not runnable examples

`makeTests(n)` creates:

```json
{ "input": "case_1", "expected_output": "expected_1" }
```

These placeholder strings have no relationship to the challenge description. A correct solution will not produce `expected_1`. The seed exists to populate dashboards and leaderboards, not to support real solving.

### 8.2 Seeded live streams have no live state

The seed writes `status = LIVE` and `startedAt`, but:

- `hlsUrl` is null;
- no Redis `session:<id>` hash exists;
- no `current_challenge_session_id` exists.

So a freshly seeded "live" stream has no video and no visible active challenge. Triggering a challenge through the API is what creates the Redis state.

### 8.3 Development reseeds on every API start

`docker-compose.yml` runs:

```text
npx prisma db push && npm run db:seed && npm run start:api
```

Every restart of the API container **wipes and recreates all data**. This is convenient for demos and dangerous for any manual testing you want to keep. Do not run this against a database you care about.

### 8.4 Demo credentials

| Role | Email | Password |
|---|---|---|
| Instructor | `instructor@devcast.io` | `password123` |
| Viewer | `viewer@devcast.io` | `password123` |
| Other viewers | `maya@`, `jordan@`, `priya@`, `diego@`, `lena@` `devcast.io` | `password123` |

These are development-only credentials. Never seed them into production.

---

## 9. Schema management

```text
server/prisma/
  schema.prisma
  seed.ts
  migrations/        ← absent / gitignored
```

Both development and production use:

```text
prisma db push
```

not `prisma migrate deploy`.

Consequences:

- No migration history, no ordered SQL files, no rollback.
- `db push` can make destructive changes (drop columns/tables) with a prompt in interactive mode; production uses `--skip-generate` non-interactively.
- Schema drift between environments is possible if a deploy runs against a database with manual changes.
- There is no seed in production; the one-shot `migrate` service only pushes the schema.

For a real deployment, switching to `prisma migrate` with reviewed migrations is the standard next step.

---

## 10. Data integrity and retention gaps

| Gap | Impact |
|---|---|
| `StreamEvent` has no unique `(streamId, seq)` | Duplicate events/sequence numbers possible |
| No transaction around seq/insert/emit | Gaps or missing events if a step fails |
| `Challenge.config` is unvalidated JSON | Runtime crashes or wrong grading |
| No constraint on one ACTIVE session per stream | Concurrent triggers can create two |
| Challenge need not belong to the stream's course | Cross-course challenge can be triggered |
| Submission language is not checked | Mismatched language accepted |
| No `userId`-leading index on submissions | `/submissions/my` may scan |
| `LeaderboardEntry` is unused | Misleading schema; dead table |
| No delete endpoints | Data only grows |
| `stream:<id>:seq` / `:events` have no TTL | Redis grows with every stream |
| HLS/VOD/FLV files have no retention job | Disk grows until manual cleanup |
| Local uploads are not on a volume | Thumbnails can vanish on redeploy |
| No audit log beyond stream events | Hard to investigate account/admin actions |
| No encryption at rest in app code | Relies on disk/volume encryption |
| Emails and hashes stored plainly | Standard, but PII handling needs policy |
| `durationSeconds` not validated | Zero/negative durations possible |
| Password change uses `KEYS` | Blocking scan on large Redis |
| Refresh-token TTL hardcoded to 7 days | May diverge from JWT env setting |
| Seed is destructive and dev-only | Safe only because it is not run in prod |

---

## 11. Common confusions

### "Is Redis the database?"

No. Postgres is durable. Redis holds live session state, replay, refresh-token allowlists, rate limits, and queues. Losing Redis loses live state and queued hints, not accounts or submissions.

### "Are leaderboards stored in `leaderboard_entries`?"

No. That table exists in the schema but is never written. Leaderboards are computed from submissions on request.

### "Is `session.seq` the event sequence?"

No. It is initialized to `"0"` and never updated. The real counter is `stream:<id>:seq`.

### "Does ending a stream delete its events?"

No. It deletes the Redis session hash only. Postgres events and the Redis replay ZSET remain.

### "Is VOD stored in Postgres?"

Only the URL is stored (`streams.vod_url`). The video files are on disk and served by Caddy.

### "Are thumbnails always in Cloudinary?"

No. If Cloudinary is not configured, the API writes to a local `uploads/` directory. That directory is not a production volume, so the file can disappear on redeploy.

### "Does the development seed give me runnable challenges?"

No. The test cases are `case_1`/`expected_1` placeholders, and the two TypeScript challenges are unsupported by the runner.

### "Is there a migration history?"

No. The project uses `prisma db push`; there is no `migrations/` directory.

### "Does deleting a course delete its streams?"

There is no delete route, and the default relation behavior is restrictive. The only cascade is `StreamEvent` on stream deletion.

### "Is data encrypted by the app?"

No application-level encryption. Passwords are bcrypt-hashed; everything else relies on infrastructure disk encryption and access control.

---

## 12. Key takeaways

1. Eight Prisma models, four enums; `LeaderboardEntry` is dead schema.
2. Postgres is the durable store; Redis is live state, replay, rate limits, and queues.
3. The stream lifecycle is SCHEDULED → LIVE → ENDED, with Redis state created at Go Live and deleted at End.
4. `StreamEvent` is the audit/replay log, but it has no unique sequence constraint.
5. Chat and challenge events are persisted; reactions, viewer counts, and hints are not.
6. VOD is a URL in Postgres plus files on disk; there is no retention policy.
7. Redis session keys are cleaned up, but stream counters and replay sets are not.
8. Development reseeds and wipes the database on every API start.
9. Seeded live streams and challenges are demo data, not a working live session.
10. The schema is managed with `db push`, not migrations.

---

## 13. Hinglish recap

Postgres me asli data rehta hai: users, courses, streams, events, challenges, sessions aur submissions. Redis temporary live state ke liye hai — `session:<streamId>` hash, event counter, last 100 events, refresh tokens, rate limits aur BullMQ queue. Video files disk par `/var/hls` me rehti hain; sirf unka URL database me save hota hai. Stream ka flow SCHEDULED → LIVE → ENDED hai; Go Live par Redis hash banta hai aur End par delete hota hai, lekin `stream:<id>:seq` aur `:events` reh jaate hain. Leaderboard kisi table me save nahi hota — submissions se calculate hota hai; `leaderboard_entries` table bilkul use nahi hoti. Development me har API restart par seed poora database clear karke demo data daal deta hai, isliye wahan important data mat rakho. Migrations ki jagah `prisma db push` use hota hai.

---

## 14. Sources

- [`server/prisma/schema.prisma`](../../server/prisma/schema.prisma)
- [`server/prisma/seed.ts`](../../server/prisma/seed.ts)
- [`server/src/lib/redis.ts`](../../server/src/lib/redis.ts)
- [`server/src/lib/socket.ts`](../../server/src/lib/socket.ts)
- [`server/src/routes/auth.ts`](../../server/src/routes/auth.ts)
- [`server/src/routes/streams.ts`](../../server/src/routes/streams.ts)
- [`server/src/routes/challenges.ts`](../../server/src/routes/challenges.ts)
- [`server/src/routes/submissions.ts`](../../server/src/routes/submissions.ts)
- [`server/src/routes/leaderboard.ts`](../../server/src/routes/leaderboard.ts)
- [`server/src/routes/uploads.ts`](../../server/src/routes/uploads.ts)
- [`server/src/services/ai-worker.ts`](../../server/src/services/ai-worker.ts)
- [`docker-compose.yml`](../../docker-compose.yml)
- [`docker-compose.prod.yml`](../../docker-compose.prod.yml)
- [`client/src/lib/achievements.tsx`](../../client/src/lib/achievements.tsx)
- [`client/src/lib/difficulty.ts`](../../client/src/lib/difficulty.ts)

---

**Previous:** [`10_FRONTEND_AND_UI.md`](10_FRONTEND_AND_UI.md) · **Next:** [`12_LIMITATIONS_AND_INTERVIEW.md`](12_LIMITATIONS_AND_INTERVIEW.md)
