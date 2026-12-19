# DevCast — Architecture, Source Walkthrough & Interview Guide

> **Repository:** https://github.com/purvil3105/DevCast  
> **Branch inspected:** `main`  
> **Commit inspected:** `bcd007240fe3c01daf7d64fd30df6afae9174602`  
> **Review date:** 22 October 2026  
> **Method:** Static inspection of application source, Prisma schema, Dockerfiles, Compose configurations, media scripts, and CI. The system was not deployed, benchmarked, or security-tested during this review.

**How to read this guide:** Start with Sections 1–3 for the big picture, Sections 4–7 for implementation details, and Sections 11–12 for interview preparation. The final sections distinguish what the source actually implements from README claims and suggested improvements.

## Contents

1. Project overview and key features
2. Overall architecture
3. Repository structure and folder responsibilities
4. Service-by-service explanation
5. Database and Redis data models
6. Complete end-to-end request/response flows
7. REST routes and real-time event contracts
8. Development and production deployment
9. Security, reliability, and scaling
10. Implementation gaps and important caveats
11. Interview presentation: short and detailed answers
12. Expected interview questions and answers
13. Suggested source-reading order
14. Glossary and source map

---

## 1. Project overview and key features

### 1.1 What problem does DevCast solve?

DevCast combines a developer livestream with an interactive coding classroom. An instructor broadcasts from OBS; learners watch the session, participate in chat, solve instructor-triggered programming challenges, run code, submit solutions, and receive automated results and optional AI guidance.

The important distinction from a normal livestream website is the **interaction surrounding the video**. Video is one subsystem; challenge timing, chat, submissions, feedback, and analytics are separate application workflows. The browser is both a video player and a coding workspace. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/README.md]

### 1.2 Main user roles

| Role | Main capabilities |
|---|---|
| Viewer / learner | Discover sessions, watch video, chat, react, inspect challenges, edit and execute code, submit solutions, view progress and rankings. |
| Instructor | Create courses and streams, obtain a stream key, start/end the application session, create and trigger challenges, reveal solutions, inspect Creator Studio analytics. |

Users can select `VIEWER` or `INSTRUCTOR` during registration. This is an open creator/learner model, not an administrator-approved teacher onboarding system. Course and stream ownership checks restrict many instructor operations to their own resources. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/auth.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/middleware/auth.ts]

### 1.3 Key features and where they live

| Feature | Main implementation | Important qualification |
|---|---|---|
| Live video | OBS → Nginx RTMP → HLS → `VideoPlayer.tsx` | Short-segment HLS, not WebRTC. |
| Authentication | Auth routes, JWT middleware, Axios interceptors | Access and refresh tokens are stored in browser local storage. |
| Live chat | REST chat route + Redis emitter + Socket.IO | Sending chat uses HTTP; receiving it uses Socket.IO. |
| Emoji reactions | Socket `send_reaction` handler | Ephemeral; not stored as replay events. |
| Coding workspace | Monaco, `ChallengePanel`, `ResultsPanel` | Editing happens in the browser; execution happens on the server-side sandbox. |
| Challenge sessions | Challenge routes, PostgreSQL, Redis session hash | One challenge definition can be launched in multiple sessions. |
| Code execution | Sandbox HTTP service + Docker CLI runner | Actual runner branches support JavaScript, Python, and C++. |
| AI hints | BullMQ worker + Gemini | Runs after deterministic tests; static hints provide fallback behavior. |
| AI challenge authoring | `generate-testcases` endpoint | This AI operation is synchronous within the HTTP request. |
| Creator Studio | Studio routes and components | Metric names have limitations explained later. |
| Recorded playback | Recording script, VOD URL, persisted stream events | Production local VOD path is more complete than the development path. |
| Thumbnails | Multer → Cloudinary, or local filesystem | Browser uploads to the API, not directly to Cloudinary. |
| Learner progress | Submission summary + derived achievements | Achievements are computed client-side, not stored in a separate table. |

Sources: application entry points, route implementations, runner, and client components. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/api-server.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/src/runner.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/lib/achievements.tsx]

---

## 2. Overall architecture

### 2.1 The right architectural description

DevCast is an **npm-workspaces monorepo with several independently running services**. Its business backend is a modular Express application, with a separate Socket.IO process, a dedicated code-execution service, and a dedicated media server. It is not necessary to describe every route file as a microservice.

Three npm workspaces exist: `client`, `server`, and `sandbox`. The `server` workspace produces two entry points: `api-server.ts` and `ws-server.ts`. The AI worker is a logical background component but currently runs inside the API process. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/package.json][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/package.json][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/api-server.ts]

### 2.2 Architecture diagram

```text
                         EXTERNAL PRODUCER
                      OBS Studio / broadcaster
                                |
                         RTMP :1935
                                v
                      +--------------------+
                      | Nginx RTMP service |
                      | ingest + HLS muxing|
                      | recording + FFmpeg |
                      +----+-----------+---+
                           |           |
        auth/done/VOD calls|           | files written to shared host storage
                           v           v
                    +-------------+  /var/hls/{live,vod,recordings}
                    | Express API |              |
                    | :3000       |              v
                    +--+-------+--+       +------------------+
                       |       |          | Caddy :80 / :443 |
                       |       |          | TLS + routing    |
                       |       |          | HLS/VOD files    |
                       |       |          +--------+---------+
                       |       |                   ^
                       |       |                   | HTTPS / WSS
                       |       |          +--------+---------+
                       |       |          | Browser: React   |
                       |       |          | HLS.js + Monaco  |
                       |       |          +------------------+
                       |       |
                       |       +---- HTTP /execute ----> Sandbox :4000
                       |                                  |
                       |                                  | Docker CLI
                       |                                  v
                       |                           short-lived language
                       |                           execution containers
                       v
                 PostgreSQL :5432
                  durable records

API process <----> Redis :6379 <----> Socket.IO process :3001 <----> Browser
     |              |
     |              +-- session state, event replay, counters,
     |                  refresh-token records, rate limits, BullMQ
     |
     +-- embedded BullMQ AI worker ----> Google Gemini
     |
     +-- thumbnail upload ------------> Cloudinary

Caddy production routing:
  /api/*       -> api:3000
  /socket.io/* -> ws:3001
  /uploads/*   -> api:3000
  /hls/*       -> shared live files
  /vod/*       -> shared VOD files
  everything else -> client:80 (Nginx serving the built React SPA)
```

**Important:** In production, Nginx media webhooks call the API directly on the Docker network. They do not need to pass through Caddy. Also, video bytes do not travel through Express or Socket.IO. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/Caddyfile][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/media-server/nginx.prod.conf][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/docker-compose.prod.yml]

### 2.3 Four different traffic paths

1. **Control path:** Browser → REST API → PostgreSQL/Redis. Examples: login, stream creation, challenge trigger, submit code.
2. **Real-time path:** API → Redis emitter → Socket.IO server → browser room. Examples: chat, challenge events, stream-end notification.
3. **Media path:** OBS → RTMP media server → HLS files → Caddy → browser video player.
4. **Execution/feedback path:** API → sandbox → execution containers → API; then API → BullMQ → Gemini → private hint event.

Keeping these paths separate prevents the application API from becoming the video bandwidth bottleneck and separates untrusted code from the normal business process. The security boundary still needs strengthening; separation alone does not make a public execution service safe.

### 2.4 Logical components versus deployed containers

| Component | Separate process/container now? | Responsibility |
|---|---|---|
| React client | Separate client container in Compose; Vite process in development | User interface. |
| REST API | Yes | Business logic and persistence. |
| Socket.IO server | Yes, but uses the same server image/codebase | Live connections and room delivery. |
| AI worker | No dedicated Compose service | BullMQ consumer embedded in API. |
| Sandbox controller | Yes | Receives grading requests and launches Docker executions. |
| Language runner | Temporary sibling containers | Runs individual test cases; C++ also has a compilation container. |
| Media server | Yes | RTMP ingest, HLS generation, recording. |
| PostgreSQL | Yes in Compose | Durable relational storage. |
| Redis | Yes in Compose | Shared transient state, messaging, and queue infrastructure. |
| Caddy | Production only | Public HTTPS entry point and file serving. |
| `migrate` | One-shot production container | Pushes the Prisma schema before application startup. |
| Gemini / Cloudinary | External services | AI inference and image storage/CDN. |

The production Compose network is named `internal`, but it is a bridge network and does not set Docker's `internal: true` isolation option. The sandbox controller therefore should not be described as having no network access; it is the spawned code containers that use `--network none`. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/docker-compose.prod.yml][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/src/runner.ts]

---

## 3. Repository structure and folder responsibilities

### 3.1 Top-level tree

```text
DevCast/
├── .github/
│   └── workflows/ci.yml
├── client/
│   ├── public/
│   └── src/
│       ├── components/
│       │   ├── auth/
│       │   ├── dashboard/
│       │   ├── landing/
│       │   ├── studio/
│       │   └── ui/
│       ├── hooks/
│       ├── lib/
│       └── pages/
│           └── studio/
├── server/
│   ├── prisma/
│   ├── scripts/
│   └── src/
│       ├── lib/
│       ├── middleware/
│       ├── routes/
│       └── services/
├── sandbox/
│   └── src/
├── media-server/
├── docs/
│   └── screenshots/
├── .env.example
├── .env.prod.example
├── Caddyfile
├── docker-compose.yml
├── docker-compose.prod.yml
├── package.json
├── package-lock.json
├── README.md
├── deploy_plan.md
└── DevCast — Latency Reduction Options & Strategy ... .md
```

This is the tracked source layout at the inspected commit. Generated folders such as `dist`, dependencies such as `node_modules`, runtime uploads, and live media segments are not source-level services.

### 3.2 Root and operations files

| Path | Role |
|---|---|
| `package.json` | Declares workspaces and launches development processes through `concurrently`; exposes database and Docker convenience scripts. |
| `package-lock.json` | Dependency lockfile used by root `npm ci` in CI. |
| `.env.example` | Development configuration template. Some comments lag behind the upload implementation. |
| `.env.prod.example` | Production configuration template for domain, credentials, and services. |
| `.gitignore` | Excludes local secrets, dependencies, and generated content. |
| `docker-compose.yml` | Development/full-container topology. Several integration assumptions require adjustment. |
| `docker-compose.prod.yml` | Single-host production topology, health checks, shared storage, and Caddy. |
| `Caddyfile` | HTTPS reverse proxy and static HLS/VOD file routes. |
| `.github/workflows/ci.yml` | Installs dependencies, generates Prisma client, type-checks server/sandbox, builds client. |
| `README.md` | Product overview, setup narrative, screenshots, and architecture claims. |
| `deploy_plan.md` | Deployment reference; validate recommendations against active configuration before using them. |
| Latency strategy Markdown document | Design background/options; not executable configuration. |
| `docs/screenshots/` | Images used by the README; no runtime application logic. |

[^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/package.json][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/.github/workflows/ci.yml]

### 3.3 Client folders

| Folder | Role and representative files |
|---|---|
| `client/public/` | Brand images and icons served without application imports. |
| `client/src/` | React application source. `main.tsx` mounts the app; `App.tsx` declares routes; `index.css` contains shared styling/theme tokens. |
| `components/` | Reusable functional UI: player, editor, challenge panel, results, leaderboard, stream cards, modals, sidebar, reactions, branding. |
| `components/auth/` | `TerminalStream.tsx`: visual terminal simulation for authentication UI. Not a real remote terminal service. |
| `components/dashboard/` | Instructor and viewer dashboards. |
| `components/landing/` | Marketing/demo widgets such as mock editor, spotlight cards, stream simulator, statistics, and top-builders card. These are presentation components, not separate backend services. |
| `components/studio/` | Live monitor, statistic cards, stream table, challenge breakdown. |
| `components/ui/` | Small UI primitives: badges, empty states, achievements, headings, shared tone definitions. |
| `hooks/` | `useSocket` manages connections; `useStreamState` manages room state; other hooks implement reveal/count-up/typewriter UI effects. |
| `lib/` | Axios API wrapper, auth storage helpers, date/language/time formatters, difficulty heuristic, derived achievement rules. |
| `pages/` | Landing, login/signup, home, live sessions, stream room, challenges, leaderboards, and settings routes. |
| `pages/studio/` | Instructor studio layout, overview, paginated history, and stream detail. |

Other important client files: `vite.config.ts` configures development proxies; `Dockerfile` builds the SPA then serves it through Nginx; `tsconfig*.json` configures TypeScript; `.oxlintrc.json` configures linting; `index.html` is the SPA HTML shell. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/App.tsx][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/vite.config.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/Dockerfile]

### 3.4 Server folders and route modules

| Folder/file | Role |
|---|---|
| `server/prisma/schema.prisma` | Defines users, courses, streams, events, challenges, sessions, submissions, and leaderboard entries. |
| `server/prisma/seed.ts` | Recreates demo data. **Destructive:** deletes existing records before reseeding. |
| `server/scripts/clear-streams.ts` | Maintenance helper for stream-related cleanup; inspect before running. |
| `src/api-server.ts` | Express app, security headers, CORS, route registration, health routes, upload serving, AI worker startup. |
| `src/ws-server.ts` | HTTP server hosting Socket.IO on its own port. |
| `src/config.ts` | Loads root `.env`, supplies defaults, validates required variables and production secrets. |
| `src/lib/` | Shared Prisma, Redis, Socket.IO/emitter, and Cloudinary integration clients/helpers. |
| `src/middleware/` | JWT authentication, role and ownership authorization, internal-secret checks, rate limiting, Zod validation. |
| `src/routes/auth.ts` | Registration, login, profile, token refresh, logout, password change. |
| `src/routes/courses.ts` | Instructor's course list and course creation. |
| `src/routes/streams.ts` | Stream discovery/details, creation/lifecycle, chat/reactions, RTMP callbacks, VOD URL, event retrieval. |
| `src/routes/challenges.ts` | Challenge authoring, AI generation, trigger/end/reveal lifecycle. |
| `src/routes/submissions.ts` | Unsaved runs, final upserts, own history, submission retrieval, session leaderboard. |
| `src/routes/leaderboard.ts` | Global ranking derived from submissions in closed sessions. |
| `src/routes/studio.ts` | Instructor analytics and per-stream breakdowns. |
| `src/routes/uploads.ts` | Authenticated multipart thumbnail uploads and cloud/local storage. |
| `src/services/ai-worker.ts` | Queue producer/consumer, Gemini hints, circuit breaker, generation helpers and fallback templates. |
| `src/services/sandbox.ts` | HTTP client for sandbox execution plus an initial code-pattern filter. |
| `server/test_db.ts` | Manual database connectivity diagnostic. |
| `server/test-gemini.js` | Manual Gemini connectivity diagnostic. |

Route modules are organizational units **inside the same API service**. They are not independently deployed services. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/api-server.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/prisma/schema.prisma][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/prisma/seed.ts]

### 3.5 Sandbox and media folders

| Path | Role |
|---|---|
| `sandbox/src/index.ts` | Express `/execute` endpoint and health route. |
| `sandbox/src/preflight.ts` | Regex-based rejection of selected dangerous patterns and oversized code. |
| `sandbox/src/runner.ts` | Creates temporary files, invokes Docker CLI, executes cases, compares outputs, removes temporary data. |
| `sandbox/test-sandbox.ts` | Manual runner experiment; not a full automated security suite. |
| `sandbox/Dockerfile` | Builds the controller and installs Docker CLI so it can talk to the mounted host Docker socket. |
| `media-server/Dockerfile` | Debian image with Nginx, RTMP module, FFmpeg, curl, bash, certificates. |
| `media-server/nginx.conf` | Development RTMP/HLS configuration using `host.docker.internal` callbacks and `/tmp` media paths. |
| `media-server/nginx.prod.conf` | Production configuration with Docker DNS callbacks and persistent `/var/hls` paths. |
| `media-server/vod_process.sh` | Converts a recording into local HLS VOD, notifies API, removes raw FLV. |
| `media-server/s3_upload.sh` | Older/development S3-style workflow; not a reliable ready-to-use storage integration. |

[^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/src/index.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/src/runner.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/media-server/Dockerfile]

---

## 4. Service-by-service explanation

### 4.1 Client service — the user-facing application

**Role:** Present the platform, manage user interaction, display video and room state, collect code, and render feedback.

**Stack and why it fits**

- **React 19:** Component-based UI for independently changing video, chat, coding, and analytics panels.
- **TypeScript:** Makes UI props and API result shapes easier to maintain. Runtime validation is still required on servers.
- **Vite:** Development server, hot reload, and production bundling.
- **React Router:** Client-side routes without full-page navigation.
- **Axios:** Shared HTTP configuration, bearer-token attachment, and token-refresh retry logic.
- **Socket.IO client:** Room events and reconnect support without implementing the WebSocket lifecycle manually.
- **HLS.js:** Plays HLS through browser media APIs where native HLS is unavailable; Safari has a native fallback.
- **Monaco:** Rich code editing; it does not itself run the submitted programs.
- **Lucide/CSS:** Icons and visual styling; not essential to backend behavior.

The reasons above are architectural interpretations of how the dependencies are used, not claims that the author documented a formal technology-selection study. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/package.json]

**Internal architecture**

```text
main.tsx
   -> App.tsx / routes
      -> page component
         -> API helpers + useSocket
         -> useStreamState reducer
         -> VideoPlayer / CodeEditor / ChallengePanel / ResultsPanel
```

`App.tsx` renders public landing/login/signup routes for a browser without a stored user, and application routes for a stored user. `CreatorStudioLayout` adds a role-based UI guard. These frontend checks improve the experience; backend authorization is the actual enforcement boundary.

`StreamPage.tsx` is the main room orchestrator: it fetches stream details, subscribes to socket events, manages code and submit/run state, provides instructor controls, and drives VOD event reconstruction. `useStreamState` centralizes state transitions instead of scattering all room-event logic across components. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/App.tsx][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/pages/StreamPage.tsx][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/hooks/useStreamState.ts]

**How it is used:** Open the website, authenticate, choose a stream, watch or broadcast, and interact with the challenge workspace. The production client container only serves static built files. React code actually runs in the user's browser, not inside that Nginx container.

### 4.2 REST API service — business logic and orchestration

**Role:** Authenticate users, enforce ownership, persist data, control stream/challenge lifecycles, dispatch code grading, and produce room events.

**Stack:** Node.js, Express, TypeScript, Prisma, PostgreSQL, JWT, bcrypt, Zod, Helmet, CORS, Multer, Redis clients, BullMQ, Gemini SDK.

**Why:** Node/Express fit an I/O-heavy coordinator; Prisma maps structured relations to typed queries; PostgreSQL enforces durable relational constraints; Zod validates selected request bodies; Redis supports shared fast-moving state and queue/messaging needs.

**Request processing**

```text
HTTP request
  -> proxy trust / security headers / CORS / JSON parsing
  -> route-specific authentication
  -> role + ownership + validation + rate limit where configured
  -> route handler
  -> Prisma / Redis / sandbox / external service
  -> JSON response
```

Security and validation are not uniformly applied to every endpoint. For example, auth uses Zod schemas, whereas several stream/challenge handlers use manual required-field checks. Health routes return process-level status rather than comprehensive dependency readiness. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/api-server.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/auth.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/challenges.ts]

**How it is used:** The browser sends `/api/*` requests. Media callbacks also call it. The API does not execute learner code in its own Node runtime; it delegates to the sandbox over HTTP.

### 4.3 Socket.IO service — live room delivery

**Role:** Maintain authenticated live connections, join rooms, send snapshots/recent chat replay, track connected sockets, broadcast viewer counts, and deliver reactions and application events.

**Stack:** Socket.IO server, HTTP server, JWT verification, Redis adapter, Prisma.

**Why separate from REST:** Persistent connections have different lifetime and scaling behavior from short HTTP requests. The separate process can be replicated independently while API processes publish through Redis.

**Connection behavior**

1. Client sends a JWT through handshake auth and a `streamId` query parameter.
2. Server verifies the JWT and requires a stream ID.
3. Socket joins `stream:<streamId>` and `user:<userId>`.
4. Redis viewer count increments.
5. Server emits a snapshot and recent replay events.
6. Viewer count is broadcast and peak may be conditionally updated in PostgreSQL.
7. Disconnect decrements the count, clamped at zero.
8. A 30-second reconciliation queries room sockets and repairs counts for live streams.

The stream room is one-to-many. The user room enables private feedback across that user's connected sockets. A connection is counted even if it belongs to an instructor or studio monitor; the metric is not unique human viewers. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/lib/socket.ts]

**Cross-process event delivery**

API routes cannot use the Socket.IO instance from the WS process because process memory is not shared. Instead, `publishStreamEvent()` uses a Redis emitter; the WS Redis adapter forwards those events to room members. This is a central design point worth explaining in an interview.

Socket.IO is not identical to raw WebSocket: it supplies its own event protocol, reconnect behavior, rooms, and optional HTTP polling transport. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/lib/socket.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/hooks/useSocket.ts]

### 4.4 AI worker — delayed hints, not authoritative grading

**Role:** Generate contextual hints after code has been executed and save an AI quality score separately from deterministic results.

**Stack:** BullMQ on Redis, Gemini SDK, Prisma, private Redis-emitted events.

**Current deployment:** Started by `initAIWorker()` in the API process. There is no separate `worker` Compose container.

**Workflow:** Dequeue job → construct tutor prompt with code/results → call Gemini → parse/sanitize hint → validate against simple leakage checks → save hint/score → emit `hint_ready` to `user:<id>`.

**Configured behavior**

- Queue name: `ai-evaluation`.
- Worker concurrency: 2 **per API process**.
- Job attempts: 3; exponential backoff starting at 2 seconds.
- Retains up to 100 completed and 500 failed jobs.
- Circuit breaker opens after 3 failures and permits a recovery attempt after 30 seconds.
- Missing API key or failures generally use a static hint.
- AI score is normalized to 0–1.

The circuit breaker converts many Gemini failures into successful fallback results, so not every model failure causes a BullMQ retry. Hint generation has no explicit application-level timeout comparable to the 12-second per-model timeout used by challenge generation. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/services/ai-worker.ts]

**Why a queue:** The learner should receive deterministic results without waiting for model latency. Queueing also limits simultaneous AI calls and gives retry infrastructure.

**Separate AI feature:** `/api/challenges/generate-testcases` calls Gemini during the HTTP request. It tries configured and fallback model names, then falls back to templates. It is not processed by the submission queue. Generated tests need instructor review; they are not proven correct merely because an LLM generated them.

### 4.5 Sandbox service — untrusted code execution

**Role:** Evaluate learner code against challenge test cases away from the normal API process.

**Stack:** Express controller, TypeScript, Node `execFileSync`, Docker CLI, language images:

- JavaScript: `node:20-alpine`.
- Python: `python:3.11-alpine`.
- C++ compilation/execution: `gcc:13`.

**Architecture**

```text
API services/sandbox.ts
   -> POST sandbox:4000/execute
      -> preflightCheck()
      -> create temporary directory
      -> write learner code
      -> compile once if C++
      -> launch one Docker execution per test case
      -> parse stdout / compare expected output
      -> remove temporary directory
      -> JSON result
```

This is not just an unrestricted `eval()` in the API. The actual runner invokes Docker containers, despite stale comments describing process-only MVP isolation. Conversely, the presence of Docker does not justify claiming the sandbox is fully hardened. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/src/index.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/src/runner.ts]

**Input/output modes**

- JavaScript can use a CommonJS exported function; the wrapper parses arguments and captures logs. It also detects selected stdin-style code patterns.
- Python can expose a callable function or use `input()`/`sys.stdin`; detection chooses the runner mode.
- C++ is compiled once, then executed with test input on stdin and also as `argv[1]`; an `INPUT` environment value is also provided.
- Raw output is parsed as JSON where possible, then compared with expected output. There is also a whitespace-insensitive comparison.

**Actual limits and limitations**

- Execution branches cap each Docker invocation to roughly 4–10 seconds, even when a smaller challenge limit is requested.
- C++ compilation has a separate 15-second controller timeout.
- Some execution branches use 128 MB, wrappers use 256 MB, compilation uses 512 MB.
- The endpoint accepts `memoryLimitMb` but does not pass it into `runCode`; memory limits are hardcoded in the runner.
- Output buffers are bounded.
- Function-wrapper containers include read-only root filesystem, dropped capabilities, and `no-new-privileges`; stdin/C++ branches do not consistently apply the same flags.
- All shown code execution containers use `--network none`.
- `execFileSync` blocks the controller event loop. Executions are not managed by a dedicated grading queue.

A per-container timeout does not imply a 10-second total submission timeout: compilation and multiple cases add up, while the API has a separate whole-request abort budget. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/src/runner.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/services/sandbox.ts]

**Why Docker:** Language runtimes and filesystem/process namespaces are easier to package and constrain. For hostile multi-tenant production use, move execution onto dedicated workers/hosts, strengthen kernel-level controls, and avoid treating a shared host Docker socket as a low-risk boundary.

### 4.6 Media server — ingest, live packaging, recording

**Role:** Accept OBS RTMP broadcasts, validate stream keys with the API, produce browser-playable HLS, record the stream, and trigger VOD conversion.

**Stack:** Debian, Nginx, `libnginx-mod-rtmp`, FFmpeg, shell scripts.

**Why:** OBS speaks RTMP; browsers generally do not. Nginx converts the incoming stream into HLS playlists and segments. This live path remuxes compatible encoded audio/video rather than generating a full bitrate ladder.

**Production live configuration**

```text
Ingest:          :1935, application live
Auth callback:   http://api:3000/api/streams/rtmp/auth
Stop callback:   http://api:3000/api/streams/rtmp/done
Live HLS files:  /var/hls/live
Target fragment: 1 second
Playlist length: 4 seconds
Recordings:      /var/hls/recordings
Recording hook:  vod_process.sh
```

The README describes approximately 2.5–3.5 seconds of video latency. This review verified tuning settings, not a reproducible measured latency result. Actual latency depends on encoder keyframes, upload/network delay, segment creation, and player buffering. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/media-server/nginx.prod.conf][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/README.md]

**HLS.js tuning:** `liveSyncDurationCount: 2`, `liveMaxLatencyDurationCount: 3`, and `maxLiveSyncPlaybackRate: 1.15` aim to stay near the live edge. `lowLatencyMode: true` does not by itself make this an Apple LL-HLS implementation with partial segments, nor does it make HLS equivalent to WebRTC. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/components/VideoPlayer.tsx]

**VOD behavior:** FFmpeg creates 1280×720 H.264/AAC HLS with 4-second segments. This does transcode and consumes CPU. Describing the entire media system as “zero CPU” would be inaccurate; live remuxing is simply much cheaper than live transcoding. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/media-server/vod_process.sh]

### 4.7 PostgreSQL — durable source of truth

**Role:** Persist accounts, ownership, course organization, stream status, challenge definitions/sessions, code submissions, results, hints, and historical stream events.

**Stack:** PostgreSQL 16 in Compose; Prisma schema and generated client.

**Why relational storage:** Ownership chains and foreign keys are important. A submission belongs to both a user and challenge session; a stream belongs to a course; the course identifies the instructor. Unique constraints prevent duplicate logical submission rows.

PostgreSQL holds durable business records. It does not store the video segments themselves. Local media directories hold video assets. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/prisma/schema.prisma][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/docker-compose.prod.yml]

### 4.8 Redis — state, messaging, authentication records, queue backend

**Role:** Several infrastructure responsibilities share Redis:

1. Live session hashes and viewer counters.
2. Per-stream sequence allocation.
3. Recent event replay logs.
4. Socket.IO adapter/emitter messaging.
5. BullMQ queue/job infrastructure.
6. Fixed-window rate-limit counters.
7. Refresh-token revocation/rotation records.

**Why:** Fast atomic counters, expiration, shared state across processes, and mature queue/pub-sub integrations. Separate publish and subscribe connections are needed because subscribed Redis connections have different operational constraints.

Production uses authentication, AOF persistence, and `noeviction`. Development uses `allkeys-lru`, which is a risky policy for a Redis instance also holding queue and auth records: eviction can remove important keys. A mature deployment may separate queue/auth state from disposable caches. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/lib/redis.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/docker-compose.yml][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/docker-compose.prod.yml]

### 4.9 Caddy — production HTTPS gateway

**Role:** Provide one public web origin, automatic TLS, HTTP/WSS reverse proxying, live/VOD file serving, and access logs.

**Why:** One origin reduces browser cross-origin complexity and avoids publicly exposing every internal port. Automatic certificate management simplifies a single-VM deployment.

Caddy serves `/hls/*` and `/vod/*` from a read-only mount of the media directory; it does not proxy those paths through the API. Live playlists/segments are marked non-cacheable; VOD has a one-day public cache policy. The client image's own Nginx handles SPA fallback. These are two distinct web servers with different jobs. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/Caddyfile][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/Dockerfile]

### 4.10 Cloudinary and local uploads

**Role:** Store and deliver stream thumbnail images, not the live video pipeline.

The browser posts multipart field `image` to the authenticated API. Multer keeps the upload in memory, limits size to 5 MB, and filters declared MIME types. The API sends a buffer to Cloudinary with a size-limiting transform up to 1280×720. Without cloud configuration, it writes to `uploads/` and returns a local URL.

**Why:** Offloads image hosting and delivery. Local fallback is convenient but needs persistent storage and stronger content validation for production. The production Compose file does not currently persist the API's local `uploads/` directory. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/uploads.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/docker-compose.prod.yml]

---

## 5. Database and Redis data models

### 5.1 Relational model

```text
User (INSTRUCTOR)
  └── Course
       ├── Stream
       │    ├── StreamEvent
       │    └── ChallengeSession ─────────┐
       └── Challenge <───────────────────┘
                         ChallengeSession
                           ├── Submission ── User
                           └── LeaderboardEntry ── User
```

| Model | Meaning | Important fields/constraints |
|---|---|---|
| `User` | Account and role | Unique email, bcrypt password hash, display name, role. |
| `Course` | Instructor-owned topic/group | Instructor foreign key, unique slug. |
| `Stream` | A scheduled/live/ended broadcast | Unique stream key, HLS/VOD URLs, timestamps, peak viewers. |
| `StreamEvent` | Durable replayable interaction | Type, sequence, JSON payload, server time, stream FK. |
| `Challenge` | Reusable problem definition | Language, starter code, JSON tests/limits, static hints. |
| `ChallengeSession` | A particular launch of a challenge in a stream | Start/end, ACTIVE/CLOSED status, duration. |
| `Submission` | One user's retained solution for one session | Composite unique `(challengeSessionId, userId)`, code, results, execution time, hint, AI score. |
| `LeaderboardEntry` | Schema support for stored rankings | Composite primary key `(challengeSessionId, userId)`. Current ranking endpoints instead compute from submissions. |

A challenge definition and a challenge session must be separate: the problem is reusable, while timing, submissions, and rankings belong to a particular launch. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/prisma/schema.prisma][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/submissions.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/leaderboard.ts]

### 5.2 Lifecycle states

```text
Stream:             SCHEDULED -> LIVE -> ENDED
ChallengeSession:   ACTIVE -> CLOSED
Submission:         EXECUTED or ERROR -> AI_EVALUATED
Schema also allows: PENDING
```

The current submission route performs code execution before persisting the row, so it normally writes `EXECUTED` or `ERROR`, not an initial durable `PENDING` job. Also, route handlers do not enforce a comprehensive transition state machine; the arrows above describe the intended normal lifecycle. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/streams.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/submissions.ts]

### 5.3 Important Redis keys

| Key pattern | Data structure | Purpose |
|---|---|---|
| `session:<streamId>` | Hash | Status, HLS URL, viewer count, current challenge, timer fields, optional revealed solution. |
| `stream:<streamId>:seq` | Integer/string counter | Allocates stream event sequence numbers. |
| `stream:<streamId>:events` | Sorted set | Recent serialized events, scored by server timestamp; trimmed to about 100 entries. |
| `refresh:<userId>:<jti>` | Expiring string | Tracks valid refresh tokens for rotation/revocation. |
| `ratelimit:sub:<userId>:<sessionId>` | Expiring counter | Final submission request budget. |
| `ratelimit:run:<userId>:<sessionId>` | Expiring counter | Separate preview-run budget. |
| `ratelimit:trigger:<streamId>` | Expiring counter | Challenge-trigger throttling. |
| BullMQ-managed keys | Multiple structures | Queue state, jobs, retries, worker bookkeeping. |

Do not confuse Socket.IO room names such as `user:<id>` with application-owned durable Redis records. Room messaging is implemented through the adapter. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/lib/socket.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/auth.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/middleware/rateLimit.ts]

---

## 6. Complete end-to-end request/response flows

### 6.1 Registration, login, and token refresh

```text
Browser -> POST /api/auth/login {email,password}
API -> PostgreSQL: find user
API -> bcrypt: compare password against hash
API -> JWT: sign short-lived access token
API -> Redis: register refresh-token jti with TTL
API -> Browser: {user, token, refreshToken}
Browser -> localStorage: save tokens and user
```

For protected requests, Axios attaches `Authorization: Bearer <access token>`. If an HTTP response is 401, the interceptor attempts `/api/auth/refresh`, stores the rotated token pair, and retries the original request once.

Refresh verifies JWT/type/JTI, checks Redis, deletes the old JTI record, reloads the user, and issues a new pair. The backend logout endpoint revokes a refresh token, but the current frontend logout helper only clears local storage; it does not call that endpoint. Existing access tokens are not immediately revoked by ordinary logout. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/auth.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/lib/api.ts]

### 6.2 Instructor creates a course and stream

1. Browser calls `POST /api/courses` with a title.
2. API checks instructor role and creates an owned course.
3. Optional thumbnail upload calls `POST /api/uploads/image`; API returns a cloud/local image URL.
4. Browser calls `POST /api/streams` with title, course ID, optional thumbnail URL.
5. API verifies course ownership.
6. API generates 32 random bytes encoded as a 64-character hex stream key.
7. PostgreSQL stores a `SCHEDULED` stream.
8. Owner receives stream ID and key; normal stream-details responses omit the explicit key field for non-owners.

The stream key is a publishing credential, not a normal display identifier. A separate leakage issue through HLS filenames is discussed in Section 10. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/courses.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/streams.ts]

### 6.3 OBS broadcast and viewer playback

```text
OBS
  -> RTMP connect to host:1935/live using stream key
Nginx
  -> POST /api/streams/rtmp/auth (form field name=streamKey)
API
  -> look up stream key; reject missing/ended key or another LIVE stream
  -> 2xx allows publishing
Nginx
  -> ingest encoded audio/video
  -> write .m3u8 playlist + .ts segments
Instructor browser
  -> PATCH /api/streams/:streamId/go-live {hlsUrl}
API
  -> PostgreSQL: status LIVE and startedAt
  -> Redis: initialize session hash
Viewer browser
  -> REST stream details and Socket.IO snapshot
  -> GET /hls/<key>.m3u8
  -> repeated playlist/segment HTTP requests
HLS.js / native player
  -> buffer, decode, play media
```

RTMP ingest and application “Go Live” are separate actions. `on_publish` authorizes ingest but does not itself mark the application session live. The go-live handler also does not currently publish a start event to already-connected viewers, so existing waiting-room clients may need reconnection/refetch behavior. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/streams.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/pages/StreamPage.tsx]

**Latency intuition:** Short segments require appropriately frequent encoder keyframes. A 1-second target fragment is not enough if the incoming keyframes arrive much less frequently. The README's OBS settings are operational prerequisites, not code-enforced guarantees.

### 6.4 Live chat and reactions

**Chat path:**

```text
Browser -> POST /api/streams/:streamId/chat {message}
API -> authenticate and trim message to 500 characters
API -> Redis INCR: allocate seq
API -> PostgreSQL: create StreamEvent
API -> Redis sorted set: save recent event and trim
API -> Redis emitter: emit chat_message to stream:<id>
WS adapter -> connected browsers: chat_message envelope
API -> sender: HTTP 201 {success:true}
Browser reducer -> append message (last 100 retained in UI)
```

There are two outputs: the REST acknowledgement and an asynchronous room event. Other clients receive the event, not the sender's HTTP response. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/streams.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/lib/socket.ts]

**Reaction path:** Browser emits `send_reaction` over Socket.IO. The WS process broadcasts `stream_reaction`. The event is not persisted. A separate REST reaction route exists but uses a process-local Socket.IO accessor that is unavailable in the split API process, catches the error, and can return success without delivering anything. The normal client uses the working socket path.

### 6.5 Instructor triggers a challenge

1. Instructor calls `POST /api/challenges/:streamId/trigger` with challenge ID and duration.
2. Middleware verifies JWT, instructor role, stream ownership, and trigger budget.
3. Handler verifies the stream is LIVE and the challenge exists.
4. Existing active sessions for that stream are closed.
5. A new `ChallengeSession` is created.
6. Redis records the active session ID and start timestamp.
7. `publishStreamEvent()` persists and broadcasts `challenge_start`.
8. Viewer reducer stores title, statement, language, starter code, duration, start time, tests, and session ID.
9. UI calculates remaining time from the server timestamp and estimated clock offset.

```text
remaining = max(0,
  durationSeconds - floor((clientNow + serverOffset - startedAt) / 1000)
)
```

This is better than assuming each browser started an identical decrementing timer. It is still approximate clock alignment and does not compensate automatically for each viewer's video playback delay. The actual trigger route prefix is `/api/challenges`, not the stale `/api/streams/.../challenges` comment in the route file. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/challenges.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/hooks/useStreamState.ts]

### 6.6 Learner clicks Run

```text
Browser -> POST /api/submissions/run {code,language,challengeSessionId}
API -> JWT + run rate limit
API -> PostgreSQL: session and full test configuration
API -> require ACTIVE session
API -> sandbox HTTP client: preflight + POST /execute
Sandbox -> preflight + Docker execution per case
Sandbox -> API: {results,stdout,stderr,executionTimeMs}
API -> Browser: {testResults,executionTimeMs,saved:false}
Browser -> ResultsPanel
```

No `Submission` row is saved and no AI evaluation is enqueued. This is a pre-submission preview, but it is **not browser-side execution**. Current code sends the configured test suite, not a separate hidden/public subset. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/submissions.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/services/sandbox.ts]

### 6.7 Learner clicks Submit and receives an AI hint

```text
Browser -> POST /api/submissions
API -> authenticate, rate limit, verify session ACTIVE
API -> sandbox: execute test suite (awaited)
Sandbox -> API: deterministic test results
API -> PostgreSQL upsert by (sessionId,userId)
API -> start enqueueAIEvaluation(...), without awaiting completion
API -> Browser: HTTP 202 + submissionId + testResults + execution time

Later:
BullMQ worker -> Gemini or static fallback
Worker -> PostgreSQL: aiHint, aiScore, aiEvaluatedAt, AI_EVALUATED
Worker -> Redis emitter -> user:<userId>
WS -> Browser: hint_ready {submissionId,hint,userId}
Browser -> update matching current submission
```

**What 202 means here:** AI feedback is pending. It does not mean the entire grading process is asynchronous, because Docker test execution already completed before the HTTP response.

**Repeat submission behavior:** The unique constraint gives one retained row per user/session. The route uses an upsert, so another accepted submit replaces code/results on that same row while the session remains ACTIVE. It does not maintain an immutable attempt history. AI jobs currently lack submission-version checks, creating an old-hint/new-code race. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/submissions.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/services/ai-worker.ts]

### 6.8 End challenge and compute rankings

1. Owner calls `POST /api/challenges/:streamId/end`.
2. API marks the current session CLOSED and clears active challenge fields in Redis.
3. API persists/broadcasts `challenge_end`.
4. Session leaderboard endpoint returns no ranking while ACTIVE.
5. After closure it computes `round(passed / total × 100)` from retained submissions.
6. Sort is score descending, then measured execution time ascending.

The global leaderboard aggregates closed-session scores by user, then uses completed-session count and total execution time as tie-breaks. AI score is not the ranking score. Test-execution duration includes container startup and test orchestration, so it should not be presented as a precise algorithm benchmark. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/submissions.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/leaderboard.ts]

### 6.9 End broadcast, process recording, replay VOD

```text
OBS stops
  -> on_publish_done callback
  -> API marks LIVE stream ENDED
  -> Redis session deleted
  -> stream_end persisted and delivered

Recording completes
  -> Nginx exec_record_done invokes vod_process.sh
  -> FFmpeg converts recorded FLV into 720p HLS VOD
  -> PATCH /api/streams/by-key/:streamKey/vod-ready
       header X-Internal-Secret
  -> API stores vodUrl
  -> script removes source recording

Viewer opens ended stream later
  -> GET stream details -> vodUrl
  -> GET historical events
  -> player fetches /vod/<key>/index.m3u8 and segments
  -> video currentTime drives reducer RESET_AND_REPLAY
  -> historical chat/challenge/solution state is reconstructed
```

Replay maps `stream.startedAt + playbackSeconds` onto event timestamps. This assumes application start time and recording start align closely; ingest before Go Live can introduce an offset. The client also fetches only the first events page, so long recordings may miss later interactions. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/media-server/vod_process.sh][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/pages/StreamPage.tsx][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/hooks/useStreamState.ts]

### 6.10 Reconnect and state recovery

A new/reconnected socket gets a snapshot from Redis plus database fallback for stream information, then recent Redis replay events. The snapshot includes the active challenge and the user's existing submission. This helps a page refresh recover more than just the latest chat message.

However, this is not a proven exactly-once event protocol. The snapshot reads `session:<id>.seq`, whereas event publication increments `stream:<id>:seq`; these counters are not kept in sync. The replay reducer mainly restores chat, and the reconnect handler does not implement a complete `lastSeq` delta protocol. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/lib/socket.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/hooks/useStreamState.ts]

---

## 7. REST routes and real-time event contracts

### 7.1 Main HTTP endpoints

Paths below are derived from the mounted router prefixes and actual handlers.

| Method | Path | Purpose |
|---|---|---|
| POST | `/api/auth/register` | Create account and token pair. |
| POST | `/api/auth/login` | Authenticate. |
| POST | `/api/auth/refresh` | Rotate refresh token and issue access token. |
| POST | `/api/auth/logout` | Revoke supplied refresh token. |
| GET/PATCH | `/api/auth/me` | Read/update profile. |
| PATCH | `/api/auth/password` | Change password, revoke refresh records. |
| GET | `/api/courses/my` | Instructor's courses. |
| POST | `/api/courses` | Create course. |
| GET/POST | `/api/streams` | List/create streams. |
| GET | `/api/streams/:id` | Stream details. |
| PATCH | `/api/streams/:streamId/go-live` | Mark live and initialize session. |
| PATCH | `/api/streams/:streamId/end` | Mark ended and broadcast. |
| POST | `/api/streams/:streamId/chat` | Persist and publish chat. |
| POST | `/api/streams/:streamId/reaction` | Alternate reaction path; currently ineffective across split processes. |
| POST | `/api/streams/rtmp/auth` | Validate Nginx publishing request by stream key. |
| POST | `/api/streams/rtmp/done` | Auto-end on broadcaster disconnect. |
| PATCH | `/api/streams/by-key/:streamKey/vod-ready` | Internal VOD callback. |
| GET | `/api/streams/:streamId/events` | Paginated historical events. |
| GET/POST | `/api/challenges` | List/create definitions. |
| POST | `/api/challenges/generate-testcases` | Synchronous AI authoring helper. |
| POST | `/api/challenges/:streamId/trigger` | Launch timed session. |
| POST | `/api/challenges/:streamId/end` | Close session. |
| POST | `/api/challenges/:streamId/reveal-solution` | Store/publish solution. |
| POST | `/api/submissions/run` | Execute without saving. |
| POST | `/api/submissions` | Execute, upsert, enqueue AI. |
| GET | `/api/submissions/my` | Own history and aggregate progress. |
| GET | `/api/submissions/:id` | Own stored submission details. |
| GET | `/api/submissions/leaderboard/:challengeSessionId` | Final session ranking. |
| GET | `/api/leaderboard/global` | Community ranking. |
| GET | `/api/studio/overview` | Instructor overview. |
| GET | `/api/studio/streams` | Paginated stream history. |
| GET | `/api/studio/streams/:id` | Owned stream analytics. |
| POST | `/api/uploads/image` | Thumbnail upload. |
| POST | Sandbox `/execute` | Internal code evaluation endpoint. |

API health endpoints are `/health` and `/api/health`; WS and sandbox each expose their own `/health`. The API helper `listChallengeSessions()` references `/api/challenges/sessions`, but no matching handler exists in the inspected challenge router. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/api-server.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/lib/api.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/challenges.ts]

### 7.2 Application event envelope

Persisted stream events normally look like:

```json
{
  "type": "chat_message",
  "seq": 42,
  "streamId": "stream-uuid",
  "payload": {
    "userId": "user-uuid",
    "user": "Learner",
    "message": "Can you explain this loop?"
  },
  "serverTime": 1790000000000
}
```

`seq` supports ordering; `streamId` scopes the session; `payload` holds event-specific data; `serverTime` supports replay/timing. Not all events have every field: private hint events do not have a stream sequence, and reaction events use a simpler ephemeral shape. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/lib/socket.ts]

| Event | Direction/scope | Persisted? | Actual behavior |
|---|---|---|---|
| `session_snapshot` | WS → socket | No | Current room/user state. |
| `event_replay` | WS → socket | Reads recent Redis log | Bundled recent events; client mainly rebuilds chat. |
| `challenge_start` | API → stream room | Yes | Active problem and timing. |
| `challenge_end` | API → stream room | Yes | Session closure. |
| `solution_reveal` | API → stream room | Yes | Server emits it; client socket subscription is missing. |
| `chat_message` | API → stream room | Yes | Chat event. |
| `stream_end` | API → stream room | Yes | Ends room playback/state. |
| `viewer_count_update` | WS → stream room | No event log | Connected socket count. |
| `hint_ready` | Worker → user room | Hint stored on submission | Private feedback. |
| `send_reaction` | Browser → WS | No | Client command. |
| `stream_reaction` | WS → stream room | No | Floating emoji effect. |
| `submission_ack`, `leaderboard_update` | Client subscribes | No current server publisher found | UI subscriptions alone do not prove a working feature. |
| `reconnect_request` | Browser → WS | No | Requests snapshot/replay. |
| `ping_client` / `pong_server` | Browser ↔ WS | No | Optional server-time response handler. |

[^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/hooks/useSocket.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/lib/socket.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/challenges.ts]

---

## 8. Development and production deployment

### 8.1 Development process model

The root command starts these processes:

```text
npm run dev
  ├── npm run dev -w server
  │     ├── tsx watch src/api-server.ts
  │     └── tsx watch src/ws-server.ts
  ├── npm run dev -w sandbox
  └── npm run dev -w client
```

Databases/media remain external processes or containers. Starting all Compose application containers and also running root `npm run dev` can create duplicate services and port conflicts. Pick one development topology. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/package.json][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/package.json]

| Service | Typical development address |
|---|---|
| Vite SPA | `http://localhost:5173` |
| REST API | `http://localhost:3000` |
| Socket.IO | `http://localhost:3001` / WebSocket transport |
| Sandbox | `http://localhost:4000` |
| RTMP | `rtmp://localhost:1935/live` |
| Media HTTP | `http://localhost:8080/hls/...` |
| PostgreSQL | `localhost:5432` |
| Redis | `localhost:6379` |

### 8.2 A practical local setup outline

These are preparation steps, **not a claim that a clean end-to-end run was verified**:

1. Install compatible Node/npm and Docker. The README says Node 20+, while CI selects Node 20; verify the exact installed Vite/toolchain engine constraints rather than assuming every Node 20 release works.
2. Run `npm ci` at the repository root.
3. Copy `.env.example` to root `.env`; set PostgreSQL, Redis, JWT, and internal secrets.
4. Start only infrastructure when using host-run app processes:

   ```bash
   docker compose up -d postgres redis rtmp
   ```

5. Generate Prisma client and apply the schema:

   ```bash
   npm run db:generate -w server
   npm run db:push -w server
   ```

6. Seed only an expendable development database:

   ```bash
   npm run db:seed -w server
   ```

7. Run `npm run dev`.
8. Configure OBS with the stream key, RTMP URL, and 1-second keyframes.
9. Test `/api/health`, `/health` on WS/sandbox, socket connection, HLS manifest, and a supported sample challenge.

**Do not run `db:seed` against real data:** the seeder begins by deleting records across the main models. Likewise, `prisma db push` is convenient for development but is not a substitute for a reviewed migration history. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/prisma/seed.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/docker-compose.prod.yml]

### 8.3 Environment responsibilities

| Variables | Read by / purpose |
|---|---|
| `DATABASE_URL` | Prisma/PostgreSQL connection. |
| `REDIS_URL` | Shared state, Socket.IO integration, queue. |
| `JWT_SECRET`, expiry settings | Access/refresh JWT signing and expiry. |
| `INTERNAL_API_SECRET` | VOD-ready callback authentication; not applied to every media callback. |
| `CORS_ORIGIN`, `WS_PUBLIC_URL` | Browser-origin policy and configured connection sources. |
| `SANDBOX_URL`, `SANDBOX_TIMEOUT_MS` | API's grading service connection and total HTTP budget. |
| `SANDBOX_PORT` | Sandbox listener; Compose supplies `PORT`, but default 4000 masks that mismatch. |
| `GEMINI_API_KEY`, `GEMINI_MODEL` | Optional AI features and selected model. |
| `CLOUDINARY_*` | Optional image-hosting integration. |
| `DOMAIN`, DB/Redis passwords | Production Compose and Caddy configuration. |
| `VITE_API_URL`, `VITE_WS_URL` | Frontend **build-time** public origins; never place secrets in them. |

The backend explicitly loads root `.env`; Vite uses the client project environment/build arguments. Root `.env` is not automatically the browser's runtime configuration. Empty production Vite URLs intentionally use the current origin and Caddy routes. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/config.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/lib/api.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/hooks/useSocket.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/Dockerfile]

### 8.4 Production topology

Production Compose starts PostgreSQL, Redis, a one-shot schema-push container, API, WS, sandbox, media server, client, and Caddy. DB and Redis health checks gate relevant services; `migrate` must finish before API/WS startup. API health checks are configured separately.

Shared host directories under `/opt/devcast/data/` hold database data, Redis persistence, media, and sandbox temporary files. Media mounts are writable in RTMP and read-only in Caddy/API. Public ports are web 80/443 and RTMP 1935; application/database ports are not published in the production file.

**Important operational caveat:** The sandbox's temporary-path mount does not currently line up with the host paths passed to sibling Docker containers. See Section 10 before treating the production stack as ready to deploy unchanged. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/docker-compose.prod.yml]

### 8.5 CI and testing scope

CI currently installs dependencies, generates Prisma client, type-checks backend and sandbox, and builds/type-checks the client. That is useful but does not exercise REST authorization, Docker grading, media ingest, queue retry semantics, browser flows, or hostile code isolation.

There are manual diagnostic scripts, not a comprehensive integration/security/load suite. This guide did not execute them or report a passing build. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/.github/workflows/ci.yml][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/test-sandbox.ts]

---

## 9. Security, reliability, and scaling

### 9.1 Existing controls

- Password hashing with bcrypt; registration uses cost 12.
- JWT verification, instructor role checks, stream/course ownership checks on many write routes.
- Fail-fast production JWT-secret validation and required internal secret.
- Zod validation on auth bodies and 1 MB JSON body limits.
- Helmet and CORS middleware on the API process.
- Separate rate-limit budgets for runs, submissions, and challenge triggers.
- Stream-key validation before RTMP publishing.
- Private per-user room for AI hints.
- Docker-based code execution, network-disabled runner containers, bounded output, CPU/memory flags, timeouts.
- AI static fallback and circuit breaker.
- Redis-backed viewer reconciliation and conditional peak updates.

These are real implementation controls, but their presence is not equivalent to a complete security review. API Helmet headers also do not automatically establish the production SPA's document CSP, because the HTML is served by the separate client/Caddy path. [^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/api-server.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/middleware/auth.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/src/runner.ts]

### 9.2 Failure handling: what really happens

| Failure | Current behavior / concern |
|---|---|
| Gemini unavailable or key absent | Static hint or authoring template fallback; core deterministic results remain independent. |
| Redis rate-limit operation fails | Rate limiter fails open. Redis retry configuration may still delay detection. Other Redis-dependent operations are not automatically available. |
| Sandbox unavailable | Grading helper can record ERROR results; request may still receive a stored submission and queued AI fallback path. |
| API-to-sandbox request times out | API aborts its fetch; this does not automatically cancel every Docker process already launched. |
| API crashes after saving a submission but before enqueue | Submission can remain without an AI job; no transactional outbox currently bridges DB and queue. |
| DB event insert succeeds but Redis/event broadcast fails | Durable history and live delivery can diverge; publication is not atomic across stores. |
| WS process crashes | Redis adapter helps other instances, but connection counts need recovery/reconciliation. |
| VOD callback fails | Script logs status but still removes raw recording; delivery retry/state handling needs improvement. |
| Host/VM fails | Current production architecture shares a single-host failure domain. |

[^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/services/sandbox.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/submissions.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/lib/socket.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/media-server/vod_process.sh]

### 9.3 Scaling plan: recommendations, not existing features

1. **Video delivery first:** Put a CDN/object-storage distribution layer in front of media, with suitable live cache policies. The single VM otherwise handles every viewer's segment download.
2. **Scale API and WS independently:** Redis adapter/emitter already provide a foundation. If HTTP long-polling is used, configure load-balancer affinity; shared pub/sub does not eliminate transport session requirements.
3. **Extract AI workers:** Separate worker replicas from API replicas; otherwise every API replica adds two AI consumers and changes external API pressure.
4. **Queue sandbox work:** Replace blocking synchronous controller calls with bounded asynchronous workers, per-user limits, job IDs, cancellation, and isolated execution hosts.
5. **Improve persistence:** Use migration files, backups, recovery drills, and transactional/outbox patterns for database-to-queue/event delivery.
6. **Make metrics honest:** Distinguish connected sockets, unique active viewers, peak concurrency, watch time, and lifetime views.
7. **Add observability:** Structured logs, request/job correlation IDs, queue depth, grading duration, video startup/rebuffering, DB/Redis health.
8. **Add real media resilience:** Multiple ingest nodes, storage lifecycle/quotas, supervised VOD jobs, and retry-safe readiness notifications.

Avoid claiming Kubernetes, WebRTC, adaptive bitrate encoding, autoscaling, or microVM isolation already exist: they do not appear in the inspected deployment.

---

## 10. Implementation gaps and important caveats

This section is useful for honest interviews and future fixes. Entries are based on static source inspection; exploitability and production impact need runtime verification.

### 10.1 Highest-priority correctness and security issues

| Issue | Evidence / consequence | Recommended correction |
|---|---|---|
| Publishing key reused in playback path | HLS URL is built as `/hls/<streamKey>.m3u8` and exposed to viewers. Hiding the explicit `streamKey` property does not hide it in the URL. | Use a distinct public playback identifier/manifest path; rotate publish keys and keep ingest credentials separate. |
| Host Docker socket exposure | Sandbox controller mounts `/var/run/docker.sock`. This grants highly privileged host orchestration access. | Dedicated execution hosts/daemon, narrow broker, rootless/stronger isolation, least privilege; avoid sharing the application host trust boundary. |
| Sibling-container temp paths mismatch | Runner passes container path `/tmp/devcast-sandbox-*` as a host bind source. Production actually stores it under host `/opt/devcast/data/sandbox-tmp`; development does not share that directory. | Explicit host/container path translation or a shared named-volume design; integration-test file visibility. |
| Timeout cleanup not guaranteed | Killing/aborting Docker CLI or HTTP fetch is not an explicit lifecycle controller for the spawned container. | Assign container names/IDs; force cleanup on timeout/cancellation; enforce cgroup and PID policies. |
| Inconsistent sandbox hardening | Stdin/C++ branches omit some flags applied to wrapper execution; compilation mounts source writable. | Uniform execution policy, non-root user, PID/resource limits, seccomp/AppArmor, patched pinned images. |
| Generated JS rejected by preflight | AI/fallback stdin templates use `require('fs')`, while API and sandbox filters reject it. | Define one supported I/O contract; allow safe stdin through controlled wrappers rather than broad arbitrary filesystem imports. |
| No authoritative deadline enforcement | Submission routes check ACTIVE status, not `startedAt + duration`. Browser timer expiry is bypassable. | Enforce deadline and closure in backend/DB transaction or scheduled job. |
| Old AI job overwrites newer submission | Upsert retains submission ID; older queued payload can update hints on newer code. | Version/hash submissions and conditionally update only the matching version; deduplicate/version jobs. |
| Refresh JWT not explicitly excluded from access verification | Access middleware and socket auth use the same signing key but do not validate token purpose/required access claims. | Separate token purpose/audience/keys and validate userId, role, type, issuer/audience as appropriate. |
| RTMP-done callback lacks internal-secret verification | Possession of a key can trigger lifecycle calls; the callback relies on key knowledge. | Restrict callback exposure and authenticate media-to-API lifecycle requests. |

[^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/pages/StreamPage.tsx][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/streams.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/src/runner.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/docker-compose.prod.yml][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/middleware/auth.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/submissions.ts]

### 10.2 Real-time, grading, and analytics gaps

- **Missing solution subscription:** Backend publishes `solution_reveal`; reducer handles it; `useSocket` does not subscribe to it. Live solution reveal is therefore not fully wired through that hook.
- **Go-live notification gap:** Handler initializes DB/Redis but emits no stream-start event. Existing sockets can retain scheduled/no-HLS state until refreshed/reconnected.
- **Telemetry event gap:** Studio listens for `submission_ack` and `leaderboard_update`, but the server has no corresponding publishers in the inspected source. Persisted submission counts remain available through REST; live counters should not be assumed correct.
- **Metric naming:** Studio `totalViews` sums each stream's peak; `avgViewers` averages those peaks across streams. These are not lifetime unique views or time-weighted average concurrency. Chat activity is a local received-message counter, not a rolling messages/minute rate.
- **Viewer count inflation:** Counts sockets, including extra tabs and studio/instructor connections. Go Live resets the Redis count; reconciliation later repairs it.
- **Snapshot/event sequence mismatch:** Snapshot sequence and publication counter use different Redis locations. Replay is not a robust exactly-once recovery mechanism.
- **Tests are not truly hidden:** Listing sanitizes tests for non-owners, but challenge-start payloads and snapshots send the complete configured suite as `sampleTestCases`; run/submit results also include expected values.
- **Challenge association validation:** Trigger checks challenge existence but not that it belongs to the same course/owner as the stream.
- **Grading language validation:** Submitted language is accepted from the request, not strongly constrained to the challenge's configured language/runner enum. Unsupported languages lack an explicit rejection branch in the runner.
- **Whitespace comparison:** Removing all whitespace can accept outputs that should differ for whitespace-sensitive problems. Use typed or problem-specific comparators.
- **Ranking timing is noisy:** Container startup and orchestration contribute to measured execution time. It is not CPU-only solution runtime.
- **Attempt history semantics:** Upsert replaces a retained submission; `submittedAt` is not updated in the update branch. Do not interpret every history item as every attempted version or latest-submit timestamp.
- **VOD replay pagination:** Client loads a single event page; API defaults to 200 events.
- **VOD clock alignment:** Recording start and application Go Live start can differ, producing replay offsets.
- **End-stream cleanup:** Ending a stream does not comprehensively close challenge sessions/reject all future submission paths by stream status. Lifecycle operations should be coordinated transactionally.

[^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/hooks/useSocket.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/lib/socket.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/studio.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/components/studio/LiveMonitorPanel.tsx][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/challenges.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/src/runner.ts]

### 10.3 Deployment/documentation caveats

- Development Nginx calls `host.docker.internal`, even though full Compose runs API under Docker DNS name `api`. Linux host-run setups may need explicit host-gateway configuration; choose the correct topology.
- Development Nginx invokes `s3_upload.sh`, but the media Dockerfile copies only `vod_process.sh`. The image also does not install AWS CLI. The older S3 script can construct a URL even if uploading fails.
- Production local upload fallback is not persisted by the current API volume mounts.
- `vod_process.sh` lacks retry-safe readiness acknowledgement and deletes source FLV after logging the callback response.
- Production “migration” uses `prisma db push`, not a checked-in Prisma migration history.
- Development API container seeds on startup; because seed is destructive, restart behavior deserves care.
- Redis TLS clients set `rejectUnauthorized: false` for `rediss://`, weakening certificate validation. Verify provider requirements and enable normal certificate verification.
- Refresh rotation is GET then DEL rather than atomic consume; concurrent HTTP 401 refreshes can race, and frontend refresh requests are not single-flight.
- Redis refresh TTL is fixed at seven days independently of configurable refresh JWT expiry.
- Login/chat/reaction paths do not have comprehensive abuse limits; the configured `hintRateLimit` is not evidence that queued hints are separately throttled on a live route.
- AI hint secrecy checks are heuristic, not a guarantee against solution leakage or prompt injection.
- `gemini-3.6-flash` is the default in code/Compose, while sample configuration mentions another model. External model availability was not verified; configure a currently supported model.
- README/editor claims mentioning TypeScript execution are broader than the actual runner branches, which implement JavaScript, Python, and C++ without TypeScript transpilation.
- The challenge catalog primarily tracks progress and links to active live challenges; do not assume a complete independent offline-practice execution service.

[^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/media-server/nginx.conf][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/media-server/Dockerfile][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/media-server/s3_upload.sh][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/lib/redis.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/config.ts][^https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/pages/ChallengesPage.tsx]

---

## 11. Interview presentation: short and detailed answers

### 11.1 A 30-second project explanation

> DevCast is an interactive live-coding learning platform. Instructors stream from OBS using RTMP; Nginx packages the stream as HLS for browser playback. A React client combines video, chat, and a Monaco coding workspace. Express manages users, streams, challenges, and submissions, while a separate Socket.IO server distributes live events through Redis. Submitted code runs in Docker-based sandbox workers, and a BullMQ/Gemini pipeline later provides private hints. PostgreSQL stores the durable application data.

### 11.2 A two-minute architecture explanation

> I explain DevCast in four paths. First, the media path: OBS publishes RTMP to Nginx, which generates short HLS segments; Caddy serves these to HLS.js in the browser. Second, the control path: React calls an Express API for authentication, stream lifecycle, challenge management, and submissions. Prisma stores relational records in PostgreSQL. Third, the interaction path: API handlers publish through a Redis emitter to a separate Socket.IO process, which broadcasts into per-stream rooms; AI hints use private user rooms. Fourth, grading and feedback: the API sends code to a separate sandbox controller that launches Docker language containers, then saves deterministic results. AI hints are queued with BullMQ and returned later, so model latency is not part of the normal result response.
>
> The current deployment is a single-host Compose stack. It has a useful separation of responsibilities, but I would not call it fully production-hardened. The highest-priority improvements are separating public playback IDs from publishing secrets, fixing sibling-container volume paths, enforcing server deadlines, versioning AI jobs, and hardening/queueing code execution.

### 11.3 A clear answer to “What did you build?”

Only claim work you personally completed. A safe structure is:

1. State the user problem.
2. Identify the exact components you owned.
3. Walk through one request across those components.
4. Explain one trade-off you made.
5. Mention a verified result, or say what you would measure.
6. Acknowledge one current limitation and its fix.

Do not invent ownership, user counts, load-test results, or latency improvements. For example, say “the player is configured for short-segment low-latency HLS” unless you personally measured the advertised delay under defined conditions.

---

## 12. Expected interview questions and answers

The answers below combine observed implementation with explicitly labeled design reasoning/recommendations. Source anchors are provided throughout the preceding sections and in the source map.

### A. Architecture and technology choices

#### Q1. What makes DevCast different from an ordinary livestream site?

**Answer:** It combines video with live, instructor-triggered coding activities: synchronized challenge metadata, an editor, deterministic sandbox evaluation, rankings, progress, and optional private AI hints. The application state and execution workflows are as important as the media stream.

#### Q2. Is this a monolith or microservices architecture?

**Answer:** It is a monorepo with a modular API and several separately running services. API and WS share one codebase but run separately; media and sandbox are separate services. The AI worker is embedded in API today. Calling every route a microservice would exaggerate the decomposition.

**Follow-up — why not split everything?** Independent services add networking, deployment, tracing, and consistency costs. Split when isolation or independent scaling justifies that cost; media, persistent connections, and untrusted code are strong boundaries here.

#### Q3. Why React and TypeScript?

**Answer:** React makes the room's independent panels composable. TypeScript helps maintain contracts across components and API helpers. Neither replaces server validation or authorization; TypeScript types do not validate arbitrary JSON at runtime.

#### Q4. Why Node/Express for the backend?

**Answer:** The API mostly coordinates network and database I/O. Express provides a small middleware/router model. The expensive execution workload belongs outside that process. The sandbox controller's blocking Docker calls are a current bottleneck, not evidence that all Node work is nonblocking.

#### Q5. Why PostgreSQL and Prisma rather than putting everything in Redis?

**Answer:** Accounts, ownership, submissions, and session history need durable relationships and constraints. Prisma provides typed access to that schema. Redis is better suited to shared counters, expiring records, messaging, and queues; it should not become the only business-record store.

#### Q6. Why is the WebSocket server a separate process?

**Answer:** Long-lived socket connections and short REST requests have different lifecycles and capacity needs. Separation lets them scale or restart independently. Redis emitter/adapter bridges the process boundary without pretending they share a Socket.IO instance.

#### Q7. Why Socket.IO rather than raw WebSocket?

**Answer:** Rooms, reconnection, event APIs, and Redis adapter support reduce custom infrastructure. The trade-offs are protocol overhead and a Socket.IO-specific client/server contract; it is not wire-compatible with a plain WebSocket client.

#### Q8. Why is Caddy used when Nginx is already present?

**Answer:** They have different roles. Nginx with the RTMP module ingests media; the client image's Nginx serves the SPA; Caddy provides public HTTPS, route dispatch, and shared HLS/VOD file delivery. These could be consolidated operationally, but the current design separates concerns.

### B. Video and real-time interaction

#### Q9. Why RTMP for ingest and HLS for playback?

**Answer:** OBS supports RTMP well, while browsers can consume HLS through HLS.js or native playback. HLS uses ordinary HTTP distribution and caching infrastructure. The trade-off is seconds of latency rather than subsecond interactive media.

#### Q10. Why not use WebRTC?

**Answer:** WebRTC is preferable for subsecond conversational interactions, but adds signaling, NAT traversal, TURN/SFU operations, and different scaling economics. Short-segment HLS is a simpler broadcast-oriented trade-off. DevCast does not currently implement WebRTC.

#### Q11. How does the project reduce HLS latency?

**Answer:** It requests 1-second HLS fragments and a 4-second playlist, recommends 1-second OBS keyframes, and configures the player to target about two segments behind live with catch-up up to 1.15×. These settings reduce delay but do not guarantee a measured latency for every network or encoder.

**Follow-up — is it LL-HLS?** Not in the standards-specific sense merely because HLS.js has `lowLatencyMode` enabled. The inspected media config does not establish a partial-segment LL-HLS workflow.

#### Q12. Does the API relay the video?

**Answer:** No. OBS reaches the media server; media files are served through Caddy in production. Express supplies metadata and authorization/lifecycle logic. Keeping video out of Express avoids making the business process the bandwidth bottleneck.

#### Q13. Is the video adaptively transcoded?

**Answer:** Not into a live multi-bitrate ladder in the inspected config. The player can display quality levels if a manifest provides them, but player UI capability is not proof of multiple encoded renditions. VOD processing creates a single 720p output.

#### Q14. How do you authenticate an OBS broadcast?

**Answer:** Each stream gets a random publishing key. Nginx's `on_publish` callback sends it to the API, which rejects unknown/ended streams and checks another-live-stream conditions. A 2xx authorizes publishing. This is key-based authorization, not a signed cryptographic webhook protocol.

**Follow-up — is the key actually secret?** Not reliably today: the default playback URL embeds the same key. Public playback identity must be separated from the publishing credential.

#### Q15. How does chat work end to end?

**Answer:** A browser sends a REST chat request. The API authenticates, persists a sequenced event in PostgreSQL, retains it in Redis's recent log, and emits through Redis. The WS process forwards it to the stream room. The HTTP acknowledgement and room broadcast are separate messages.

#### Q16. How are challenge timers synchronized?

**Answer:** Clients receive a server start timestamp and duration and estimate clock offset from server time. Remaining time is derived from wall-clock time rather than relying on identical timer ticks. This helps late joins and reloads, but is not exact clock synchronization or video-frame alignment.

#### Q17. What happens on reconnect?

**Answer:** The server sends a current snapshot and recent replay events. The snapshot restores active problem/submission information; replay restores recent chat. The current sequence handling needs correction, so I would not claim exactly-once replay or perfect recovery after arbitrary Redis loss.

#### Q18. Can Redis pub/sub guarantee event delivery?

**Answer:** No. It distributes events to currently subscribed consumers and is not a durable delivery log. PostgreSQL events and the Redis replay set provide separate recovery data, but database persistence and publication are not transactional. A production design could use an outbox and idempotent consumers.

### C. Code execution, grading, and AI

#### Q19. Does Monaco execute the code?

**Answer:** No. Monaco edits text. Run/Submit sends the code to Express, which calls the sandbox service. Docker language containers execute it and return results.

#### Q20. What is the difference between Run and Submit?

**Answer:** Run evaluates without saving a submission or enqueueing AI. Submit evaluates, upserts the retained user/session row, and starts AI evaluation. They have separate rate-limit budgets so preview runs do not consume all final-submit allowance.

#### Q21. Is all grading asynchronous?

**Answer:** No. Deterministic test execution is awaited before the HTTP result. Only subsequent AI feedback is queued. HTTP 202 therefore means AI feedback is still pending, not that code execution has merely been accepted into a grading queue.

#### Q22. What does the sandbox actually isolate?

**Answer:** Code runs in spawned Docker containers with network disabled and resource flags. Some branches add read-only filesystem and capability restrictions. But the controller has the host Docker socket and inconsistent policies across branches, so this is not a completed strong multi-tenant isolation story.

#### Q23. Are regex filters sufficient to stop malicious code?

**Answer:** No. They can reject obvious patterns and reduce accidental misuse, but dynamic languages and alternate syntax can bypass blacklists. The boundary must be enforced by isolation, least privilege, filesystem/network restrictions, resource controls, and a hardened execution host.

#### Q24. What is wrong with Docker-in-Docker file mounts here?

**Answer:** It is actually sibling-container execution through the host Docker daemon, not a nested daemon. Docker interprets bind source paths on the host. The controller's `/tmp/...` path does not automatically refer to the same host path, so code files may be absent inside the execution container. Host-path translation or a shared-volume design is required.

#### Q25. How are infinite loops and resource abuse handled?

**Answer:** Docker invocations have timeouts, memory and CPU limits, and output bounds. But killing the CLI is not a complete container cleanup strategy, limits are inconsistent, there is no explicit PID limit in the shown commands, and total grading time can exceed one case timeout. I would add named job containers, explicit cleanup, uniform cgroup policies, and a bounded worker queue.

#### Q26. Why use BullMQ for AI hints?

**Answer:** Model calls are variable-latency and optional. BullMQ decouples them from immediate results, controls concurrency, and provides retry bookkeeping. Here it runs in API with concurrency two; extracting it into a worker service would improve independent scaling and failure isolation.

#### Q27. What is a circuit breaker and how is it used?

**Answer:** It stops repeatedly calling a failing dependency. After three failures, this worker opens the breaker and uses fallback hints for a cooldown. After 30 seconds it permits recovery attempts. The state is per process, not shared globally across API replicas.

#### Q28. Does AI decide whether the solution passes?

**Answer:** The test runner determines pass/fail. AI returns a separate hint and quality score. Session/global leaderboard scores derive from test pass ratios, not Gemini's opinion. This separation is important for explainability and consistent ranking.

#### Q29. What if Gemini is unavailable?

**Answer:** Hint evaluation generally falls back to authored/static hints. Challenge generation falls back to templates after failed model attempts or immediately when no key is configured. Core test execution can still function, provided database, Redis-dependent route work, and sandbox are healthy.

#### Q30. Can AI-generated tests be trusted automatically?

**Answer:** No. Generated expected outputs and generic fallback templates can be incorrect or mismatched to the statement. Instructors should review them; stronger validation would run a trusted reference solution and verify constraints before publishing.

#### Q31. How would you prevent an old AI response from attaching to new code?

**Answer:** Add a submission version or immutable attempt ID and include it in the job. When saving the hint, require that version/code hash to still match. Deduplicate jobs by version and make completion idempotent. The current shared upsert ID alone is not enough.

#### Q32. Are hidden tests protected?

**Answer:** Not consistently. The listing endpoint sanitizes them for non-owners, but live challenge events/snapshots send the configured cases as samples, and result payloads reveal expected outputs. A real hidden-test model needs separate public/private suites and sanitized responses throughout every transport.

### D. Data, authentication, and consistency

#### Q33. Why separate Challenge from ChallengeSession?

**Answer:** Challenge is reusable content; ChallengeSession is a timed occurrence attached to a stream. Submissions and leaderboard calculations belong to the occurrence, enabling reuse without mixing different sessions' results.

#### Q34. How do you prevent duplicate submissions?

**Answer:** A composite unique constraint covers user and challenge session. The route upserts against it, keeping one retained row. That prevents duplicate logical rows but deliberately permits replacement; immutable attempt history would require a separate attempt/version model.

#### Q35. How does refresh-token rotation work?

**Answer:** The refresh JWT includes a JTI registered in Redis. Refresh verifies it, checks the record, removes the old record, and issues a new pair. The idea supports revocation, but consume-and-rotate should be atomic and the frontend should coordinate concurrent refreshes to avoid races.

#### Q36. Where are tokens stored, and what are the risks?

**Answer:** In local storage. This makes bearer-token attachment simple but exposes tokens to successful script injection. HttpOnly secure cookies are an alternative, with appropriate SameSite and CSRF design. Regardless of storage, token purpose/claims and output sanitization need correct enforcement.

#### Q37. Is role authorization enough for instructor operations?

**Answer:** No. An instructor must also own the affected course/stream. The code implements many ownership checks, but challenge trigger also needs to verify the selected challenge belongs to the allowed course/owner. UI guards are never sufficient.

#### Q38. Is the rate limiter sliding window?

**Answer:** No. It uses Redis INCR plus an expiry set on the first request: a fixed-duration counter window. The implementation itself acknowledges the fixed-window trade-off. It can burst near rollover and INCR/EXPIRE are not atomic together; Lua or an appropriate algorithm would strengthen it.

#### Q39. Why use a conditional database update for peak viewers?

**Answer:** Updating only when stored peak is lower avoids blind read-modify-write lost updates and reduces unnecessary writes. It records a maximum, not a full attendance time series. The underlying count still represents sockets, and Redis resets/crashes require reconciliation.

#### Q40. Are DB, Redis, and socket publication one atomic transaction?

**Answer:** No. Event publication increments a Redis counter, writes PostgreSQL, updates Redis replay, then emits. Failure between steps can produce gaps or missed live delivery. An outbox pattern can atomically couple business changes and a durable event intent, then publish with retries and deduplication.

### E. Operations, performance, and improvements

#### Q41. How would the system behave with 10,000 viewers?

**Answer:** The current single-host configuration does not demonstrate that capacity. Media bandwidth is likely the first major issue, followed by socket connections, event fan-out, Redis/DB workload, and grading load. I would put media behind a CDN, load-test separately by subsystem, scale WS/API, and isolate queued execution workers before claiming a number.

#### Q42. What is the current sandbox throughput bottleneck?

**Answer:** `execFileSync` blocks the controller process while Docker compilation/cases run, and cases run sequentially. Container startup also adds latency. A bounded queue with asynchronous orchestration and multiple isolated workers would improve utilization without unbounded spawning.

#### Q43. How does the system replay chat alongside recorded video?

**Answer:** Stream events store timestamps. During VOD playback, the browser adds player currentTime to stream start time and rebuilds applicable event state. To make this robust, align recording/application clocks, fetch all event pages, index events, and handle seeks efficiently.

#### Q44. What does Creator Studio's “average viewers” actually mean?

**Answer:** Current code divides the sum of stream peaks by the number of streams. It is an average of peaks, not a time-weighted concurrent-viewer average. I would relabel it or collect a proper attendance time series.

#### Q45. What tests would you add first?

**Answer:** Ownership/authorization tests; publish-key leakage regression; refresh token-purpose and rotation tests; challenge deadline tests; supported-language and generated-template compatibility; real Docker mount/timeout cleanup tests; stale AI-version tests; cross-process event delivery; VOD pagination/replay; and a full OBS-to-playback smoke test. CI type-checking alone cannot prove these behaviors.

#### Q46. What would you improve first before production?

**Answer:** First isolate publish credentials and harden/move code execution. Then fix Docker temp mounts, enforce deadlines/lifecycle state, version AI jobs, and repair missing socket wiring. After correctness/security, improve deployment persistence, event delivery, observability, and media distribution.

#### Q47. What performance numbers can you honestly claim?

**Answer:** Configuration values and directly inspected behavior, not unmeasured outcomes. The README advertises a latency range, but I would only claim a measured improvement after defining encoder/network conditions, capturing end-to-end timestamps, and repeating the test. I would report distributions rather than a single best case.

#### Q48. What is the most important architectural lesson from this project?

**Answer:** Different workloads need different boundaries: video distribution, persistent room events, relational business data, untrusted code, and optional AI do not belong in one undifferentiated request handler. Separation improves clarity, but contracts, credentials, state consistency, and failure handling determine whether those boundaries are reliable.

---

## 13. Suggested source-reading order

For an efficient code walkthrough, read in this order:

1. Root `package.json` — understand workspaces and process startup.
2. `docker-compose.prod.yml` + `Caddyfile` — understand actual deployed network/storage boundaries.
3. `server/prisma/schema.prisma` — understand the domain model.
4. `server/src/api-server.ts` + `config.ts` — understand request entry and configuration.
5. `routes/auth.ts` + `middleware/auth.ts` — understand identity and ownership.
6. `routes/streams.ts` — understand stream creation, ingest authorization, chat, end/VOD.
7. `lib/socket.ts` + `ws-server.ts` — understand cross-process events, rooms, snapshots, counts.
8. `routes/challenges.ts` — understand reusable problems versus launched sessions.
9. `routes/submissions.ts` + `services/sandbox.ts` — understand Run/Submit orchestration.
10. `sandbox/src/index.ts`, `preflight.ts`, `runner.ts` — inspect the real execution boundary.
11. `services/ai-worker.ts` — understand queued hints versus synchronous authoring.
12. `client/src/lib/api.ts` — map browser actions to actual endpoints.
13. `client/src/hooks/useSocket.ts` + `useStreamState.ts` — map events to UI state.
14. `client/src/pages/StreamPage.tsx` + `VideoPlayer.tsx` — assemble the full room workflow.
15. `routes/studio.ts` + studio components — inspect metric semantics.
16. `media-server/nginx.prod.conf` + `vod_process.sh` — finish with media lifecycle and replay.

**Best interview preparation exercise:** Draw the four traffic paths from memory, then trace one submission and one broadcast without looking at the README. Explain one source-backed limitation in each subsystem.

---

## 14. Glossary and source map

### 14.1 Short glossary

| Term | Meaning in DevCast |
|---|---|
| RTMP | Broadcaster-to-media-server ingest protocol. |
| HLS | HTTP playlist-and-segment video delivery protocol. |
| Remuxing | Repackaging encoded media without re-encoding its video/audio content. |
| Transcoding | Decoding/re-encoding media; used by the VOD conversion script. |
| VOD | Video on demand: recorded playback rather than current live ingest. |
| Stream key | Credential authorizing a broadcaster; should not be public playback identity. |
| SPA | Browser application with client-side routes. |
| JWT | Signed token carrying authentication claims. |
| JTI | Token identifier used to track refresh validity/revocation. |
| Room | Socket.IO group for scoped broadcasts. |
| Redis adapter | Bridges Socket.IO events across WS instances/processes. |
| Redis emitter | Lets a non-Socket.IO process publish into Socket.IO rooms. |
| BullMQ | Redis-backed job queue and worker framework. |
| Circuit breaker | Temporarily avoids a failing external dependency. |
| Upsert | Update an existing logical row or create it when absent. |
| Outbox | Durable publication intent recorded with a business transaction, then delivered asynchronously. |
| Sandbox | Controlled execution environment for untrusted programs; strength depends on actual isolation controls. |

### 14.2 Core implementation sources

These links are pinned to the inspected commit so the explanation remains auditable if `main` changes.

- [Workspace scripts](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/package.json)
- [Production topology](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/docker-compose.prod.yml)
- [Development topology](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/docker-compose.yml)
- [Gateway routes](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/Caddyfile)
- [Database model](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/prisma/schema.prisma)
- [API entry point](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/api-server.ts)
- [WebSocket entry point](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/ws-server.ts)
- [Rooms, event persistence, Redis emitter](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/lib/socket.ts)
- [Authentication and token lifecycle](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/auth.ts)
- [Authorization middleware](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/middleware/auth.ts)
- [Streams and media callbacks](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/streams.ts)
- [Challenge lifecycle](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/challenges.ts)
- [Submission lifecycle](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/routes/submissions.ts)
- [AI queue, prompts, fallbacks](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/services/ai-worker.ts)
- [Sandbox HTTP client](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/server/src/services/sandbox.ts)
- [Sandbox controller](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/src/index.ts)
- [Actual Docker runner](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/sandbox/src/runner.ts)
- [Client API contract](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/lib/api.ts)
- [Client socket subscriptions](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/hooks/useSocket.ts)
- [Client room reducer](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/hooks/useStreamState.ts)
- [Main stream room](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/pages/StreamPage.tsx)
- [Video player configuration](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/client/src/components/VideoPlayer.tsx)
- [Production media configuration](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/media-server/nginx.prod.conf)
- [Recorded media processing](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/media-server/vod_process.sh)
- [CI coverage](https://github.com/purvil3105/DevCast/blob/bcd007240fe3c01daf7d64fd30df6afae9174602/.github/workflows/ci.yml)

---

**Final takeaway:** DevCast is best understood as an interactive learning system built around a broadcast pipeline—not as a video player with an editor added. Its strengths are the separation of media, control, live interaction, execution, and optional AI. Its most important next step is making those boundaries secure, consistent, and operationally reliable.
