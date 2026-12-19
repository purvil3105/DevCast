# DevCast — Start Here

> **What this is:** a 13-part, beginner-friendly guide to the DevCast repository.
> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602` (2026-10-16)
> **Guide written:** 2026-10-25
> **Method:** static reading of source, configuration, schema, Docker files, and CI.
> **Important:** no application was started, no load test was run, and no security test was run while writing this guide.

---

## 1. The 30-second explanation

DevCast is a live coding classroom.

```text
┌──────────────────┐   RTMP video    ┌─────────────────────────┐
│ Instructor + OBS │ ──────────────► │ Nginx RTMP / HLS server │
└──────────────────┘   port 1935     └────────────┬────────────┘
                                                  │ HLS files + HTTP
                                                  ▼
┌──────────────────┐   HTTPS / WS    ┌─────────────────────────┐
│ Viewer browser   │ ◄─────────────► │ Caddy → API + WS + SPA  │
│ React + Monaco   │                 └──────┬──────────┬───────┘
└──────────────────┘                        │          │
                                            ▼          ▼
                                   ┌────────────┐ ┌────────────┐
                                   │ PostgreSQL │ │   Redis    │
                                   └────────────┘ └────────────┘
                                            ▲          ▲
                                            │          │
                                   ┌────────┴──────────┴───────┐
                                   │ Sandbox + Gemini AI worker │
                                   └───────────────────────────┘
```

In one sentence: **the instructor streams with OBS, viewers watch HLS, everyone gets the same live challenge over Socket.IO, code runs in a separate sandbox service, and Gemini writes a hint asynchronously.**

---

## 2. Who this guide is for

| Reader | Start with | Goal |
|---|---|---|
| Complete beginner | `00` → `01` → `02` → `03` | Understand the product and the big boxes |
| Developer joining the repo | `03` → `04` → `05` | Run it and trace one request |
| Backend learner | `05` → `07` → `08` → `09` | Understand API, realtime, sandbox, AI |
| Frontend learner | `03` → `05` → `10` | Understand routes, state, API client |
| Data / database learner | `05` → `11` | Understand models, Redis keys, lifecycle |
| Interview preparation | `01` → `02` → `12` | Explain trade-offs and admit gaps honestly |
| Debugging a real issue | `04` troubleshooting → `12` known gaps | Find the likely cause quickly |

---

## 3. The 13 files

| # | File | Question it answers | Level |
|---|---|---|---|
| 00 | `00_START_HERE.md` | What am I looking at? | Easy |
| 01 | `01_WHAT_IS_DEVCAST.md` | What does the product do, and for whom? | Easy |
| 02 | `02_ARCHITECTURE_OVERVIEW.md` | What are the big boxes, ports, and trust boundaries? | Easy–Medium |
| 03 | `03_REPOSITORY_TOUR.md` | Which folder/file does what? | Easy |
| 04 | `04_LOCAL_DEVELOPMENT.md` | How do I run it safely? | Medium |
| 05 | `05_REQUEST_AND_DATA_FLOW.md` | What happens on login, go-live, submit, replay? | Medium |
| 06 | `06_LIVE_VIDEO_PIPELINE.md` | How does video get from OBS to the browser? | Medium |
| 07 | `07_REALTIME_LAYER.md` | How do Socket.IO, rooms, Redis, and reconnects work? | Medium–Hard |
| 08 | `08_CODE_EXECUTION_SANDBOX.md` | How is untrusted code executed and graded? | Hard |
| 09 | `09_AI_AND_ASYNC_JOBS.md` | How do BullMQ and Gemini produce hints? | Medium–Hard |
| 10 | `10_FRONTEND_AND_UI.md` | How is the React app organised? | Medium |
| 11 | `11_DATA_MODEL_AND_STORAGE.md` | What is stored where, and why? | Medium |
| 12 | `12_LIMITATIONS_AND_INTERVIEW.md` | What is missing, risky, or misunderstood? | Medium–Hard |

---

## 4. Three reading paths

### Path A — "I have never seen this repo" (about 60 minutes)

1. Read this file.
2. Read `01_WHAT_IS_DEVCAST.md`.
3. Read `02_ARCHITECTURE_OVERVIEW.md`.
4. Skim `03_REPOSITORY_TOUR.md`.
5. Read `04_LOCAL_DEVELOPMENT.md` but **do not run destructive commands yet**.
6. Read `05_REQUEST_AND_DATA_FLOW.md`.

### Path B — "I need to change a feature" (about 45 minutes)

1. `03_REPOSITORY_TOUR.md` — find the right folder.
2. `05_REQUEST_AND_DATA_FLOW.md` — find the API and event.
3. The topic file: `06` video, `07` realtime, `08` sandbox, `09` AI, `10` UI, `11` data.
4. `12_LIMITATIONS_AND_INTERVIEW.md` — check known traps before editing.

### Path C — "I have an interview tomorrow" (about 40 minutes)

1. Draw the diagram in `02_ARCHITECTURE_OVERVIEW.md` from memory.
2. Learn the two traces in `05_REQUEST_AND_DATA_FLOW.md`: **submit code** and **go live**.
3. Learn the realtime rules in `07_REALTIME_LAYER.md`.
4. Learn the sandbox boundaries in `08_CODE_EXECUTION_SANDBOX.md`.
5. Practise the Q&A in `12_LIMITATIONS_AND_INTERVIEW.md`.

---

## 5. Documentation rules used here

### 5.1 "Verified" means "seen in code"

Statements such as "the API listens on port 3000" come from `server/src/config.ts`, not from the README. When the README makes a claim that cannot be proven by reading code, the guide says **README claim** or **not benchmarked**.

### 5.2 Development and production are kept separate

| Topic | Development | Production |
|---|---|---|
| Compose file | `docker-compose.yml` | `docker-compose.prod.yml` |
| Reverse proxy | none in Compose; Vite dev server or the client Nginx container | Caddy with automatic HTTPS |
| API URL in browser | `http://localhost:3000` (Docker client) or same-origin via Vite proxy | same-origin `/api` |
| WebSocket URL | `ws://localhost:3001` or same-origin via Vite proxy | same-origin `/socket.io` |
| HLS URL | `http://localhost:8080/hls/<key>.m3u8` | `https://<domain>/hls/<key>.m3u8` |
| Database start | `prisma db push` **and reseed on every API start** | one-shot `prisma db push`, no seed |
| Redis persistence | `allkeys-lru`, no password | AOF `everysec`, password, `noeviction` |

### 5.3 "Not tested" is stated on purpose

The repository has **no automated test files** and CI only type-checks/builds. Unless a section explicitly says "runtime verified", assume the behaviour was read from source only.

### 5.4 Do not treat untracked files as part of this guide

At inspection time the working tree contained two untracked documents:

- `DevCast_Architecture_and_Interview_Guide.md`
- `DevCast_Explained.md`

They were not modified, and this guide does not depend on them. This guide was written from the tracked code at the commit above.

---

## 6. Ten facts to remember

1. **There are two backend processes from one codebase:** REST API on `3000` and Socket.IO on `3001` (`server/src/api-server.ts`, `server/src/ws-server.ts`).
2. **The browser never talks to PostgreSQL or Redis directly.** It talks to the API, the WS server, and HLS files.
3. **PostgreSQL is the source of truth; Redis is live state, replay cache, rate limits, and queue transport.**
4. **Video is not sent through Express.** Nginx RTMP ingests it and writes HLS files; Caddy serves those files in production.
5. **The live challenge is a `ChallengeSession`, not a `Challenge`.** The definition is reusable; the session is one run inside one stream.
6. **Socket.IO events are persisted twice:** PostgreSQL for VOD history and a capped Redis sorted set for live reconnect replay.
7. **The API and WS server communicate through Redis**, not by calling each other over HTTP.
8. **The sandbox is a separate HTTP service** that asks the host Docker daemon to start sibling containers. It is not a per-submission microVM.
9. **Gemini runs asynchronously in a BullMQ worker inside the API process.** If the API process is down, hints stop.
10. **The README's latency number is a claim, not a measurement in the repo.** The code has low-latency HLS settings, but no benchmark or guarantee.

---

## 7. Safety before you run anything

These commands are **destructive or surprising**:

| Command / behaviour | Why it is dangerous |
|---|---|
| `docker compose up` (development) | The `api` service runs `prisma db push && npm run db:seed` on **every start**. The seed deletes users, courses, streams, challenges, submissions, and events first. |
| `npm run db:seed` | Same full reseed. All local data is lost. |
| `npm run db:push` | Changes the schema without a migration history. Fine for local experiments, risky on shared data. |
| `tsx server/scripts/clear-streams.ts` | Deletes stream-related data. Read the script before running it. |
| Production `migrate` service | Uses `prisma db push --skip-generate`, not reviewed SQL migrations. There is no migration folder in git (it is ignored). |

**Never read or print `.env`, `.env.prod`, or any secret file.** The repository contains `.env.example` and `.env.prod.example` with placeholders only.

---

## 8. Source-of-truth links

| What | Where |
|---|---|
| Product claims and screenshots | [`README.md`](../../README.md) |
| Development topology | [`docker-compose.yml`](../../docker-compose.yml) |
| Production topology | [`docker-compose.prod.yml`](../../docker-compose.prod.yml) |
| HTTPS routes | [`Caddyfile`](../../Caddyfile) |
| Database schema | [`server/prisma/schema.prisma`](../../server/prisma/schema.prisma) |
| Seed data and demo accounts | [`server/prisma/seed.ts`](../../server/prisma/seed.ts) |
| Runtime configuration | [`server/src/config.ts`](../../server/src/config.ts) |
| API entry point | [`server/src/api-server.ts`](../../server/src/api-server.ts) |
| WS entry point | [`server/src/ws-server.ts`](../../server/src/ws-server.ts) |
| Socket.IO rooms, snapshot, replay | [`server/src/lib/socket.ts`](../../server/src/lib/socket.ts) |
| React routes | [`client/src/App.tsx`](../../client/src/App.tsx) |
| Client API contract | [`client/src/lib/api.ts`](../../client/src/lib/api.ts) |
| Sandbox runner | [`sandbox/src/runner.ts`](../../sandbox/src/runner.ts) |
| Media server configs | [`media-server/nginx.conf`](../../media-server/nginx.conf), [`media-server/nginx.prod.conf`](../../media-server/nginx.prod.conf) |
| CI | [`\.github/workflows/ci.yml`](../../.github/workflows/ci.yml) |

---

## 9. Hinglish recap

DevCast ek **live coding classroom** hai. Instructor OBS se stream karta hai, Nginx usse HLS me badal deta hai, viewer browser me video dekhta hai. Live challenge Socket.IO se sabko same time milta hai. Code alag sandbox service me chalta hai, aur Gemini ka hint background job se aata hai. API aur WebSocket do alag processes hain, aur dono Redis ke through baat karte hain. Sabse pehle `01`, `02`, `03` padho; code chalane se pehle `04` ka warning section zaroor padho.

---

**Next:** [`01_WHAT_IS_DEVCAST.md`](01_WHAT_IS_DEVCAST.md)
