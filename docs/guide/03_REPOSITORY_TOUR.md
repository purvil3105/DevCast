# 03 — Repository Tour

> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602`
> **Read this after:** [`02_ARCHITECTURE_OVERVIEW.md`](02_ARCHITECTURE_OVERVIEW.md)

This is a "where is what" guide. Use it when you need to change something and do not know which folder owns it.

---

## 1. Top-level tree

```text
DevCast/
├── client/                 React 19 + Vite SPA (browser)
│   ├── src/
│   │   ├── components/     reusable UI + stream workspace pieces
│   │   ├── pages/          route-level screens
│   │   ├── hooks/          socket, stream state, small UI hooks
│   │   ├── lib/            API client, formatting, achievements
│   │   └── main.tsx        React entry point
│   ├── public/             static logos/icons
│   ├── Dockerfile          build → nginx:alpine
│   ├── vite.config.ts      dev server + /api and /socket.io proxy
│   └── package.json
│
├── server/                 Node 20 + Express + Prisma + Socket.IO
│   ├── src/
│   │   ├── api-server.ts   REST API entry point
│   │   ├── ws-server.ts    Socket.IO entry point
│   │   ├── config.ts       env loading + validation
│   │   ├── routes/         HTTP route modules
│   │   ├── services/       AI worker + sandbox client
│   │   ├── middleware/     auth, rate limit, Zod validation
│   │   └── lib/            Prisma, Redis, Socket.IO, Cloudinary
│   ├── prisma/
│   │   ├── schema.prisma   database schema
│   │   └── seed.ts         demo data (destructive)
│   ├── scripts/            operational scripts
│   ├── Dockerfile          build → production runner
│   └── package.json
│
├── sandbox/                code execution service
│   ├── src/
│   │   ├── index.ts        Express /execute + /health
│   │   ├── preflight.ts    static code filter
│   │   └── runner.ts       Docker CLI execution
│   ├── Dockerfile          installs docker-cli
│   └── package.json
│
├── media-server/           Nginx RTMP + HLS + VOD
│   ├── nginx.conf          development config
│   ├── nginx.prod.conf     production config
│   ├── vod_process.sh      FLV → HLS VOD + API callback
│   ├── s3_upload.sh        legacy/development S3 script
│   └── Dockerfile          Debian + Nginx RTMP + FFmpeg
│
├── docs/
│   ├── guide/              ← this 13-file guide
│   └── screenshots/        README images
│
├── .github/workflows/ci.yml  type-check + client build
├── Caddyfile               production HTTPS routing
├── docker-compose.yml      development topology
├── docker-compose.prod.yml production topology
├── .env.example            placeholder development env
├── .env.prod.example       placeholder production env
├── README.md               product overview + claims
├── deploy_plan.md          long deployment reference (not audited here)
└── package.json            npm workspaces + convenience scripts
```

Files that exist locally but are **not** part of the tracked source:

- `.env` (root), `client/.env`, `server/.env` — local secrets; never read or commit.
- `node_modules/`, `dist/` — generated.
- `scratch/` — gitignored local experiments.
- `server/uploads/` — local thumbnail fallback output, gitignored.

At inspection time there were also two untracked top-level documents (`DevCast_Architecture_and_Interview_Guide.md`, `DevCast_Explained.md`). They are not part of this guide and were not modified.

---

## 2. Root files

| File | Responsibility | Read it when… |
|---|---|---|
| `package.json` | npm workspaces (`server`, `client`, `sandbox`) and top-level scripts | You want the one-command dev flow |
| `docker-compose.yml` | local 7-service topology | You want to run everything in Docker |
| `docker-compose.prod.yml` | production single-host topology | You deploy or debug production |
| `Caddyfile` | production HTTPS routing | A URL 404s or WebSocket fails in production |
| `.env.example` | documented development variables | You are setting up `.env` |
| `.env.prod.example` | documented production variables | You are preparing a server |
| `README.md` | product description, screenshots, setup | You need the intended feature list |
| `deploy_plan.md` | long-form deployment notes | You need operational detail; verify against Compose |
| `.gitignore` | ignores env files, builds, migrations, uploads | You wonder why `server/prisma/migrations` is absent |

### Important root fact

`server/prisma/migrations/` is **ignored** by `.gitignore`. Production runs `prisma db push`, so the repository does **not** contain a reviewed SQL migration history.

---

## 3. `client/` — the browser app

### 3.1 Entry and routing

| File | What it does |
|---|---|
| `client/src/main.tsx` | Mounts React and imports global CSS |
| `client/src/App.tsx` | Auth gate + all routes + sidebar shell |
| `client/vite.config.ts` | Port `5173`; proxies `/api` → `127.0.0.1:3000` and `/socket.io` → `127.0.0.1:3001` |

### 3.2 Routes (actual)

| Path | Component | Who sees it | Purpose |
|---|---|---|---|
| `/` (logged out) | `LandingPage` | public | Marketing page |
| `/login` | `LoginPage` | public | Login |
| `/signup` | `LoginPage` | public | Same component as login |
| `/` (logged in) | `HomePage` | both roles | Role-based dashboard |
| `/live` | `LiveSessionsPage` | both | Browse sessions |
| `/stream/:streamId` | `StreamPage` | both | Video + chat + IDE |
| `/studio` | `StudioOverview` | instructor | Creator analytics |
| `/studio/streams` | `StreamHistory` | instructor | Paginated stream table |
| `/studio/streams/:id` | `StreamDetail` | instructor | Per-stream analytics |
| `/challenges` | `ChallengesPage` | both | Practice catalogue |
| `/leaderboards` | `LeaderboardsPage` | both | Global + per-session ranks |
| `/settings` | `SettingsPage` | both | Profile, password, placeholders |
| `*` | redirect to `/` | — | Catch-all |

The app only renders the sidebar shell when `localStorage.devcast_user` exists. There is no server-side route guard; it is a client-side gate.

### 3.3 Important client files

| File | Responsibility | Notes |
|---|---|---|
| `lib/api.ts` | Axios instance, JWT header, auto-refresh, all typed API calls | Reads/writes `localStorage` |
| `hooks/useSocket.ts` | Socket.IO connection + event listener list | Listens to a fixed set of event names |
| `hooks/useStreamState.ts` | Reducer for snapshot, challenge, chat, viewers, VOD replay | Central live-state model |
| `components/VideoPlayer.tsx` | HLS.js player, controls, quality menu, error recovery | Handles localhost HLS URL rewriting |
| `components/ChallengePanel.tsx` | Challenge header, timer, Run/Submit, sample tests | Timer uses server offset |
| `components/CodeEditor.tsx` | Monaco wrapper | Displays `solution.js/.py` |
| `components/ResultsPanel.tsx` | Test results + AI hint slide-in | Shows "Analyzing your code…" |
| `components/InstructorChallengeView.tsx` | Instructor challenge controls | Trigger/end/reveal UI |
| `components/Leaderboard.tsx` | Polls leaderboard every 5 s | Not event-driven |
| `components/LiveReactions.tsx` | Floating emoji overlay | Reaction origin is the WS hook |
| `components/CreateStreamModal.tsx` | Thumbnail upload + course reuse/create + stream create | Instructor only |
| `pages/StreamPage.tsx` | Orchestrates all stream pieces | The most important frontend file |
| `pages/SettingsPage.tsx` | Profile/password + placeholder preferences | Some controls are not wired |
| `pages/LandingPage.tsx` | Marketing page with simulator and fake metrics | Not backed by real data |
| `lib/achievements.tsx` | Client-side badge derivation | No achievement table in DB |
| `lib/difficulty.ts` | Difficulty inferred from test-case count | `≤2` Easy, `≤4` Medium, else Hard |

### 3.4 Components by area

```text
components/
├── auth/TerminalStream.tsx        login page visual simulator
├── dashboard/
│   ├── ViewerDashboard.tsx        viewer home
│   └── InstructorDashboard.tsx    instructor home
├── studio/
│   ├── StatCard.tsx               metric card
│   ├── LiveMonitorPanel.tsx       socket telemetry
│   ├── StreamTable.tsx            history table
│   └── ChallengeBreakdown.tsx     per-challenge stats
├── landing/
│   ├── StatsBar.tsx               fake counters + marquee
│   ├── StreamSimulator.tsx        animated mock stream
│   ├── CodeEditorMock.tsx         fake editor
│   ├── SpotlightCard.tsx          visual effect
│   └── TopBuildersCard.tsx        mock leaderboard
├── ui/                            Badge, StatCard, EmptyState, etc.
├── Sidebar.tsx                    navigation + theme toggle
├── StreamCard.tsx                 session card
├── CreateStreamModal.tsx          instructor stream creation
├── CreateChallengeModal.tsx       challenge creation
├── VideoPlayer.tsx                HLS player
├── ChallengePanel.tsx             challenge bar
├── CodeEditor.tsx                 Monaco
├── ResultsPanel.tsx               results + hint
├── Leaderboard.tsx                5 s polling table
├── LiveReactions.tsx              floating emojis
├── InstructorChallengeView.tsx    instructor-only controls
└── DevCastLogo.tsx / BrandMark.tsx
```

### 3.5 Client build

- `npm run build` runs `tsc -b && vite build`.
- The Dockerfile builds with `VITE_API_URL` and `VITE_WS_URL` build args, then copies `dist/` into `nginx:alpine`.
- The client Nginx config is generated inline in the Dockerfile with `try_files ... /index.html` for SPA routing.

---

## 4. `server/` — API + WS + AI worker

### 4.1 Entry points

| File | Starts | Listens | Key initialisation |
|---|---|---|---|
| `src/api-server.ts` | Express REST | `PORT` (3000) | Helmet, CORS, JSON, routes, `initAIWorker()`, Prisma connect retry |
| `src/ws-server.ts` | Express + HTTP server + Socket.IO | `WS_PORT` (3001) | `initSocketIO()`, `/health` |

`server/package.json` runs both in development with `concurrently` and `tsx watch`.

### 4.2 Routes

| File | Mount | Main responsibilities |
|---|---|---|
| `routes/auth.ts` | `/api/auth` | register, login, me, refresh, logout, profile, password |
| `routes/streams.ts` | `/api/streams` | list/detail/create, go-live, end, chat, reaction, RTMP auth/done, VOD ready, event history |
| `routes/courses.ts` | `/api/courses` | instructor course list/create |
| `routes/challenges.ts` | `/api/challenges` | generate tests, list/create, trigger/end/reveal |
| `routes/submissions.ts` | `/api/submissions` | run, submit, leaderboard, my history, single submission |
| `routes/uploads.ts` | `/api/uploads` | instructor image upload |
| `routes/leaderboard.ts` | `/api/leaderboard` | global ranking |
| `routes/studio.ts` | `/api/studio` | overview, stream list, stream detail |

### 4.3 Middleware

| File | Exports | Behaviour |
|---|---|---|
| `middleware/auth.ts` | `authenticate`, `requireRole`, `requireInternalSecret`, `requireStreamOwner` | Bearer JWT; role check; shared secret; stream ownership |
| `middleware/rateLimit.ts` | `rateLimit` + four configured limiters | Redis `INCR` + `EXPIRE`; fails open |
| `middleware/validate.ts` | `validateBody` | Zod parse; 400 on failure |

### 4.4 Services

| File | Responsibility |
|---|---|
| `services/sandbox.ts` | API-side preflight + HTTP call to `SANDBOX_URL/execute` + timeout handling |
| `services/ai-worker.ts` | BullMQ queue/worker, Gemini hints, circuit breaker, test-case generation, static fallbacks |

### 4.5 Libraries

| File | Responsibility |
|---|---|
| `lib/prisma.ts` | Singleton Prisma client |
| `lib/redis.ts` | Three ioredis connections: general, subscriber, publisher |
| `lib/socket.ts` | Socket.IO init, auth, rooms, snapshot, replay, Redis emitter, `publishStreamEvent`, `publishToUser` |
| `lib/cloudinary.ts` | Cloudinary config + `cloudinaryConfigured` flag |

### 4.6 Prisma and scripts

| File | Responsibility |
|---|---|
| `prisma/schema.prisma` | 8 models, 4 enums, indexes |
| `prisma/seed.ts` | **Deletes all data**, then creates users/courses/challenges/streams/sessions/submissions |
| `scripts/clear-streams.ts` | Destructive stream cleanup; read before running |

Manual/scratch scripts (not part of CI, do not treat as a test suite):

- `server/test_db.ts`
- `server/test-gemini.js`
- `sandbox/test-sandbox.ts`

---

## 5. `sandbox/` — code execution service

| File | Responsibility |
|---|---|
| `src/index.ts` | Express app, `POST /execute`, `GET /health`, port `4000` |
| `src/preflight.ts` | Stronger static filter + 50 KB code-size cap |
| `src/runner.ts` | Temp directory, Docker CLI, per-language run, output comparison, cleanup |
| `Dockerfile` | Node 20 + `docker-cli`; needs host Docker socket at runtime |
| `test-sandbox.ts` | Manual script, not CI |

**Common confusion:** the root command `npm run dev:sandbox` runs this service. The "sandbox" is not the npm package manager's sandbox and not a browser iframe.

---

## 6. `media-server/` — video pipeline

| File | Responsibility |
|---|---|
| `nginx.conf` | Development RTMP + HLS + recording; callbacks to `host.docker.internal:3000` |
| `nginx.prod.conf` | Production RTMP + HLS + recording; callbacks to `api:3000`; paths under `/var/hls` |
| `vod_process.sh` | Production: FFmpeg FLV → HLS VOD, PATCH API, delete FLV |
| `s3_upload.sh` | Legacy/development: transcode + optional S3 copy + PATCH API |
| `Dockerfile` | Debian Bookworm + Nginx + RTMP module + FFmpeg + curl; copies only `nginx.conf` and `vod_process.sh` |

**Important:** the Dockerfile copies `nginx.conf`, not `nginx.prod.conf`. Production overrides the config by bind-mounting `nginx.prod.conf` in Compose.

**Second important:** `s3_upload.sh` is **not copied** into the image. Development `nginx.conf` calls it, so the development VOD hook cannot find the script. See `06` and `12`.

---

## 7. `docs/` — documentation and images

| Path | Contents |
|---|---|
| `docs/guide/` | this 13-file guide |
| `docs/screenshots/` | 5 PNGs referenced by the README |

The screenshots are UI references, not runtime proof.

---

## 8. CI

`.github/workflows/ci.yml` runs on pushes/PRs to `main`:

```text
checkout
  → setup Node 20
  → npm ci
  → npm run db:generate -w server
  → npx tsc --noEmit (server)
  → npx tsc --noEmit (sandbox)
  → npm run build -w client (tsc -b + vite build)
```

It does **not**:

- start Postgres or Redis;
- run the sandbox;
- run integration tests;
- run the media server;
- run lint;
- build Docker images;
- scan dependencies or secrets.

---

## 9. "Where do I change…?" recipes

| I want to… | Start here | Then check |
|---|---|---|
| Add a REST endpoint | `server/src/routes/*.ts` | mount in `api-server.ts`, client call in `lib/api.ts` |
| Change auth rules | `server/src/middleware/auth.ts` | `routes/auth.ts`, client token storage |
| Add a Socket.IO event | `server/src/lib/socket.ts` | `client/hooks/useSocket.ts` listener list, reducer action |
| Change live state shape | `server/src/lib/socket.ts` snapshot + `client/hooks/useStreamState.ts` | both ends and VOD replay |
| Change the DB schema | `server/prisma/schema.prisma` | run `db:push`, update routes and seed |
| Change challenge grading | `server/src/routes/submissions.ts` | `sandbox/src/runner.ts` output comparison |
| Add a language | `sandbox/src/runner.ts` + preflight | challenge language values, editor, AI templates |
| Change video latency | `media-server/nginx*.conf` + `VideoPlayer.tsx` | OBS keyframe interval; measure, do not assume |
| Change VOD flow | `media-server/vod_process.sh` | Compose mounts, Caddy `/vod`, DB `vodUrl` |
| Change public routes / TLS | `Caddyfile` | Compose ports, client build args |
| Change demo data | `server/prisma/seed.ts` | **it deletes data** |
| Change CI | `.github/workflows/ci.yml` | package scripts |

---

## 10. Files you should not casually edit

| File | Why |
|---|---|
| `.env`, `.env.prod`, `client/.env`, `server/.env` | Secrets; never commit or print |
| `server/prisma/seed.ts` | Destructive: deletes all tables before inserting |
| `server/scripts/clear-streams.ts` | Destructive |
| `docker-compose.yml` API command | It reseeds on every start |
| `Caddyfile` | A typo can take down all HTTPS routes |
| `media-server/nginx*.conf` | Syntax errors stop RTMP/HLS |
| `sandbox/src/runner.ts` | Security-sensitive; test thoroughly |

---

## 11. Common confusions

### "Why are there two `package.json` for the server?"

There is one `server/package.json`; the root `package.json` only defines workspaces and convenience scripts. `npm run dev -w server` delegates to the server workspace.

### "Why does `server/` contain `dist/`?"

Because it was built locally. `dist/` is gitignored and regenerated by `npm run build`.

### "Is `sandbox/test-sandbox.ts` an automated test?"

No. It is a manual script, and CI does not run it. The repository has no test runner configuration.

### "Where is the database migration folder?"

Ignored and absent. The project uses `prisma db push`.

### "Where is the code that renders the landing page metrics?"

`client/src/components/landing/StatsBar.tsx` uses hard-coded numbers (`8420`, `24`, `18642`). They are not fetched from the API.

### "Where is the real leaderboard update event?"

Nowhere. `Leaderboard.tsx` polls. The string `leaderboard_update` exists only as a listener case in the client.

---

## 12. Key takeaways

1. `client/` is the browser; `server/` is API + WS + AI; `sandbox/` executes code; `media-server/` handles video.
2. The root Compose files are the deployment truth, not the README.
3. `StreamPage.tsx`, `lib/socket.ts`, `routes/streams.ts`, `routes/submissions.ts`, and `sandbox/src/runner.ts` are the highest-value files to read.
4. The client is a static SPA; the server does not render HTML.
5. The sandbox and media server are separate failure domains.
6. No automated tests exist; CI is a compile check.

---

## 13. Hinglish recap

Repo me chaar bade hisse hain: `client` (browser UI), `server` (API + WebSocket + AI worker), `sandbox` (code chalane wali service), aur `media-server` (RTMP/HLS/VOD). Root me Compose aur Caddy deployment batate hain. `StreamPage.tsx` frontend ka dil hai; `lib/socket.ts` realtime ka dil hai; `submissions.ts` + `runner.ts` grading ka dil hai. `seed.ts` chalane se pehle soch lo — wo sab data delete karta hai.

---

## 14. Sources

- [`package.json`](../../package.json)
- [`client/src/App.tsx`](../../client/src/App.tsx)
- [`client/src/lib/api.ts`](../../client/src/lib/api.ts)
- [`server/src/api-server.ts`](../../server/src/api-server.ts)
- [`server/src/ws-server.ts`](../../server/src/ws-server.ts)
- [`server/prisma/schema.prisma`](../../server/prisma/schema.prisma)
- [`sandbox/src/index.ts`](../../sandbox/src/index.ts)
- [`media-server/Dockerfile`](../../media-server/Dockerfile)
- [`\.github/workflows/ci.yml`](../../.github/workflows/ci.yml)
- [`\.gitignore`](../../.gitignore)

---

**Previous:** [`02_ARCHITECTURE_OVERVIEW.md`](02_ARCHITECTURE_OVERVIEW.md) · **Next:** [`04_LOCAL_DEVELOPMENT.md`](04_LOCAL_DEVELOPMENT.md)
