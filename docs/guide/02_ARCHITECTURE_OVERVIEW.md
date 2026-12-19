# 02 — Architecture Overview

> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602`
> **Read this after:** [`01_WHAT_IS_DEVCAST.md`](01_WHAT_IS_DEVCAST.md)

This file is the map. Later files zoom into one box at a time.

---

## 1. The system in one diagram

```text
                          ┌──────────────────────────────────────────┐
                          │              EXTERNAL SERVICES            │
                          │  ┌────────────────┐  ┌─────────────────┐  │
                          │  │ Google Gemini  │  │   Cloudinary    │  │
                          │  │  (AI hints /   │  │  (thumbnail CDN)│  │
                          │  │  test cases)   │  │                 │  │
                          │  └───────▲────────┘  └────────▲────────┘  │
                          └──────────┼────────────────────┼───────────┘
                                     │ HTTPS              │ HTTPS
                                     │                    │
┌───────────────────┐    RTMP        │                    │
│  Instructor + OBS │───────────────┐│                    │
└───────────────────┘  port 1935     ││                    │
                                     ▼│                    │
┌──────────────────────────────────────────────────────────────────────┐
│                         DOCKER HOST / VPS                             │
│                                                                       │
│  ┌────────────────────────┐        ┌──────────────────────────────┐  │
│  │ Nginx RTMP / HLS       │        │ Caddy reverse proxy          │  │
│  │ container              │        │ container                    │  │
│  │ - RTMP ingest :1935    │        │ - HTTPS :443                 │  │
│  │ - HLS writer           │        │ - /api/*    → api:3000       │  │
│  │ - VOD transcode script │        │ - /socket.io/* → ws:3001     │  │
│  └───────────┬────────────┘        │ - /hls/*, /vod/* → files     │  │
│              │ writes              │ - /* → client:80             │  │
│              ▼                     └──────────────┬───────────────┘  │
│  ┌────────────────────────┐                       │                  │
│  │ Host disk              │                       │ HTTP / WS        │
│  │ /opt/devcast/data/hls  │                       ▼                  │
│  │  ├─ live/              │        ┌──────────────────────────────┐  │
│  │  ├─ recordings/        │        │ Browser (React SPA)          │  │
│  │  └─ vod/               │        │ - HLS.js video               │  │
│  └────────────────────────┘        │ - Monaco editor              │  │
│                                    │ - Socket.IO client           │  │
│  ┌────────────────────────┐        └──────────────┬───────────────┘  │
│  │ API container :3000    │◄─────── HTTP ─────────┘                  │
│  │ - Express REST         │                                          │
│  │ - JWT auth             │        ┌──────────────────────────────┐  │
│  │ - BullMQ AI worker     │───────►│ Sandbox container :4000      │  │
│  └──────┬──────────┬──────┘  HTTP  │ - preflight                  │  │
│         │          │               │ - docker CLI                 │  │
│         │          │               └──────────────┬───────────────┘  │
│         ▼          ▼                              │ Docker socket    │
│  ┌───────────┐ ┌───────────┐                      ▼                  │
│  │PostgreSQL │ │  Redis 7  │             ┌──────────────────────┐    │
│  │   16      │ │ live state│             │ Sibling containers   │    │
│  │ durable   │ │ + queue   │             │ gcc / python / node  │    │
│  └───────────┘ └─────▲─────┘             └──────────────────────┘    │
│                      │                                               │
│  ┌───────────────────┴───┐                                           │
│  │ WS container :3001    │                                           │
│  │ Socket.IO + Redis     │                                           │
│  │ adapter + rooms       │                                           │
│  └───────────────────────┘                                           │
└──────────────────────────────────────────────────────────────────────┘
```

**How to read the arrows**

- `RTMP` = live video publish from OBS to Nginx.
- `writes` = Nginx writes HLS/VOD files to host disk.
- `HTTP / WS` = browser talks to Caddy, which forwards to API or WS.
- `HTTP` between API and sandbox = internal JSON call to `/execute`.
- `Docker socket` = the sandbox asks the host daemon to create sibling containers.
- `HTTPS` upward = API calls Gemini and Cloudinary.
- Redis arrows are omitted for clarity; both API and WS connect to Redis.

---

## 2. Context diagram (who depends on whom)

```text
┌──────────────┐   watches video, sends chat, submits code   ┌──────────────┐
│   Viewer     │ ──────────────────────────────────────────► │   DevCast    │
│  (browser)   │ ◄────────────────────────────────────────── │   system     │
└──────────────┘   HLS video, events, results, hints         └──────┬───────┘
                                                                     │
┌──────────────┐   publishes RTMP, triggers challenges              │
│  Instructor  │ ──────────────────────────────────────────►        │
│  + OBS       │ ◄──────────────────────────────────────────        │
└──────────────┘   studio analytics                                 │
                                                                     │
                        ┌────────────────────────────────────────────┘
                        │
          ┌─────────────┼──────────────┬─────────────────┐
          ▼             ▼              ▼                 ▼
   ┌────────────┐ ┌───────────┐ ┌────────────┐ ┌────────────────┐
   │ PostgreSQL │ │   Redis   │ │  Gemini    │ │  Cloudinary    │
   │ durable DB │ │ live/queue│ │ AI service │ │ image CDN      │
   └────────────┘ └───────────┘ └────────────┘ └────────────────┘
```

The system owns PostgreSQL, Redis, and the HLS files. It depends on Gemini and Cloudinary but degrades if they are unavailable (static hints, local thumbnails).

---

## 3. Container diagram (production)

```text
                         Internet
                            │
                            │ 443/TLS
                            ▼
                 ┌─────────────────────┐
                 │ caddy               │
                 │ image: caddy:2      │
                 └──┬──────┬──────┬────┘
                    │      │      │
       /api/*       │      │      │  /*
       /uploads/*   │      │      │
                    ▼      │      ▼
          ┌──────────────┐ │  ┌──────────────┐
          │ api          │ │  │ client       │
          │ node:20      │ │  │ nginx:alpine │
          │ :3000        │ │  │ :80          │
          └──┬────┬──────┘ │  └──────────────┘
             │    │        │
             │    │        │ /socket.io/*
             │    │        ▼
             │    │  ┌──────────────┐
             │    │  │ ws           │
             │    │  │ node:20      │
             │    │  │ :3001        │
             │    │  └──┬───────────┘
             │    │     │
             │    └─────┼──────────────┐
             │          │              │
             ▼          ▼              ▼
      ┌───────────┐ ┌────────┐   ┌──────────────┐
      │ postgres  │ │ redis  │   │ sandbox      │
      │ :5432     │ │ :6379  │   │ :4000        │
      └───────────┘ └────────┘   └──────┬───────┘
                                        │ docker.sock
                                        ▼
                                 ┌──────────────┐
                                 │ host Docker  │
                                 │ daemon       │
                                 └──────┬───────┘
                                        │ creates
                                        ▼
                                 ┌──────────────┐
                                 │ gcc/python/  │
                                 │ node siblings│
                                 └──────────────┘

      ┌────────────────────────┐
      │ rtmp (Nginx)           │
      │ :1935 RTMP             │
      │ writes /var/hls        │
      └────────────────────────┘
```

Not drawn: the `migrate` one-shot container and the Caddy data volumes. They do not participate in request handling.

### Production service list

| Service | Image / build | Exposed to host | Talks to |
|---|---|---|---|
| `postgres` | `postgres:16-alpine` | no | — |
| `redis` | `redis:7-alpine` | no | — |
| `migrate` | `server` build | no | postgres |
| `api` | `server` build | no | postgres, redis, sandbox, Gemini, Cloudinary |
| `ws` | `server` build | no | postgres, redis |
| `sandbox` | `sandbox` build | no | host Docker socket |
| `rtmp` | `media-server` build | **1935** | api (webhooks), host disk |
| `client` | `client` build | no | — |
| `caddy` | `caddy:2-alpine` | **80, 443, 443/udp** | api, ws, client, host HLS disk |

### Development service list

| Service | Exposed to host | Difference from production |
|---|---|---|
| `postgres` | `5432` | password `devcast_dev`; no healthcheck |
| `redis` | `6379` | no password; `allkeys-lru` |
| `rtmp` | `1935`, `8080` | dev config; callbacks to `host.docker.internal` |
| `api` | `3000` | runs `db push && db:seed` on every start |
| `ws` | `3001` | dev JWT secret |
| `sandbox` | `4000` | host Docker socket, **no** `/tmp` bind mount |
| `client` | `80` | built with `http://localhost:3000` and `ws://localhost:3001` |
| Caddy | — | not present |

---

## 4. Process/module diagram inside `server/`

The same build produces two entry points.

```text
server/src/
├── api-server.ts ──► Express app + AI worker
│   ├── /api/auth        → routes/auth.ts
│   ├── /api/streams     → routes/streams.ts
│   ├── /api/courses     → routes/courses.ts
│   ├── /api/challenges  → routes/challenges.ts
│   ├── /api/submissions → routes/submissions.ts
│   ├── /api/uploads     → routes/uploads.ts
│   ├── /api/leaderboard → routes/leaderboard.ts
│   └── /api/studio      → routes/studio.ts
│
└── ws-server.ts ──► Socket.IO server only
    ├── JWT handshake middleware
    ├── rooms stream:<id>, user:<userId>
    ├── snapshot + replay
    └── Redis adapter + emitter
```

Shared modules:

| Module | Used by API | Used by WS | Purpose |
|---|---|---|---|
| `config.ts` | yes | yes | env loading + fail-fast validation |
| `lib/prisma.ts` | yes | yes | single Prisma client |
| `lib/redis.ts` | yes | yes | three Redis connections |
| `lib/socket.ts` | yes (emitter only) | yes (server + adapter) | event publishing, rooms, snapshot |
| `middleware/auth.ts` | yes | no (JWT is verified inline) | HTTP auth |
| `services/ai-worker.ts` | yes | no | queue + worker |

### Why this split matters

The API process **does not have a Socket.IO server instance**. `getIO()` throws there. Any API route that needs to broadcast must use `publishStreamEvent()` (Redis emitter), not `io.to(...)`.

This is exactly why:

- chat works from the API (`publishStreamEvent`);
- stream end works from the API (`publishStreamEvent`);
- the reaction route is effectively broken (`getIO()` throws, and the error is swallowed).

---

## 5. Port map

| Port | Protocol | Development | Production | Who connects |
|---|---|---|---|---|
| `1935` | RTMP | exposed | exposed | OBS |
| `8080` | HTTP (HLS) | exposed | **not exposed** | browser in dev only |
| `3000` | HTTP (REST) | exposed | internal | Caddy → api |
| `3001` | HTTP + WS | exposed | internal | Caddy → ws |
| `4000` | HTTP (sandbox) | exposed | internal | api → sandbox |
| `5432` | PostgreSQL | exposed | internal | api, ws, migrate |
| `6379` | Redis | exposed | internal | api, ws, sandbox? (no) |
| `80` | HTTP | client container | Caddy | browser |
| `443` | HTTPS | — | Caddy | browser |
| `5173` | Vite dev server | host | — | developer browser |

`sandbox` does **not** use Redis. It only executes code and returns JSON.

---

## 6. Data ownership

| Data | Primary store | Secondary store | Why |
|---|---|---|---|
| Users, password hashes, roles | PostgreSQL | — | Durable identity |
| Courses, streams, challenge definitions | PostgreSQL | — | Durable catalogue |
| Challenge sessions | PostgreSQL | Redis active pointer | History + fast live lookup |
| Submissions and test results | PostgreSQL | — | Durable grading history |
| Stream events | PostgreSQL `stream_events` | Redis ZSET `stream:<id>:events` | VOD history + fast replay |
| Live viewer count | Redis hash `session:<id>` | periodically `Stream.peakViewers` | Fast increments + durable peak |
| Refresh token revocation | Redis `refresh:<userId>:<jti>` | — | TTL-based revocation |
| Rate limits | Redis counters | — | Cheap windows |
| AI jobs | Redis (BullMQ) | PostgreSQL submission row | Queue + durable result |
| Thumbnails | Cloudinary or local `uploads/` | URL in PostgreSQL | CDN or fallback |
| Live HLS / recordings / VOD | Host disk | — | Large binary files |
| Frontend session | Browser `localStorage` | — | Access + refresh token + user JSON |

---

## 7. Trust boundaries

```text
UNTRUSTED
  │
  │  user input: chat, code, titles, emoji, file uploads
  ▼
┌─────────────────────────────┐
│ Browser                     │  ← tokens in localStorage; no HttpOnly cookie
└──────────────┬──────────────┘
               │ HTTPS / WSS
               ▼
┌─────────────────────────────┐
│ Caddy                       │  ← TLS termination; path routing only
└──────────────┬──────────────┘
               │ internal Docker network
               ▼
┌─────────────────────────────┐
│ API + WS                    │  ← JWT, role checks, Zod on some bodies,
│                             │    rate limits on run/submit/trigger
└──────────────┬──────────────┘
               │ HTTP (sandbox)
               ▼
┌─────────────────────────────┐
│ Sandbox service             │  ← regex preflight, then Docker CLI
└──────────────┬──────────────┘
               │ Docker socket (privileged host access)
               ▼
┌─────────────────────────────┐
│ Sibling execution container │  ← network none, memory/CPU caps,
│                             │    timeouts; not a microVM
└─────────────────────────────┘
```

### Important boundary facts

1. **The sandbox container has `/var/run/docker.sock`.** Anyone who can run commands inside that container can control the host Docker daemon. This is a large trust assumption.
2. **The API trusts `X-Internal-Secret` for VOD callbacks.** If the secret leaks, anyone can set a stream's `vodUrl`.
3. **JWT is stored in `localStorage`.** Any XSS can read it. The app uses React escaping and Helmet CSP, but that is mitigation, not a guarantee.
4. **Uploads are limited to images ≤ 5 MB** and checked by MIME type. The file is held in memory and sent to Cloudinary or written locally.
5. **Caddy does not authenticate `/hls` or `/vod`.** Anyone with the URL can fetch the segments if they can reach the domain.

---

## 8. Development vs production architecture

### Development

```text
Browser :5173 (Vite)
   │  /api/* proxy
   ├──────────────────────────► API :3000 ──► Postgres :5432
   │  /socket.io/* proxy                     └► Redis :6379
   └──────────────────────────► WS :3001
                                        │
Browser ── direct HTTP ────────────────► Nginx :8080/hls
                                        │
OBS ── RTMP :1935 ─────────────────────► Nginx
                                        │
                              on_publish → host.docker.internal:3000
```

Or, with `docker compose up`:

```text
Browser :80 (client container)
   │  absolute URLs baked at build time
   ├──────────────────────────► API :3000
   ├──────────────────────────► WS :3001
   └──────────────────────────► Nginx :8080/hls
```

There is **no Caddy** in development. CORS must allow the browser origin.

### Production

```text
Browser :443
   │
   ▼
Caddy
   ├─ /api/*        → api:3000
   ├─ /uploads/*    → api:3000
   ├─ /socket.io/*  → ws:3001
   ├─ /hls/*        → file_server /var/hls/live
   ├─ /vod/*        → file_server /var/hls/vod
   └─ /*            → client:80 (SPA)

OBS :1935 → rtmp container → api:3000 webhooks
```

Production builds the client with **empty** `VITE_API_URL` and `VITE_WS_URL`, so the browser uses same-origin URLs. This is why Caddy can route everything on one domain.

---

## 9. Request and event paths

### 9.1 A normal REST request

```text
Browser
  │ HTTPS
  ▼
Caddy /api/*
  │ reverse_proxy
  ▼
Express app
  │ helmet → cors → json → route → auth → rate limit → handler
  ▼
Prisma → PostgreSQL
  │
  ▼
JSON response
  │
  ▼
Browser
```

### 9.2 A live event

```text
API handler
  │ publishStreamEvent(streamId, type, payload)
  ├─ INCR stream:<id>:seq
  ├─ INSERT stream_events
  ├─ ZADD stream:<id>:events
  └─ Redis PUBLISH via Emitter
           │
           ▼
   Redis adapter in every WS process
           │
           ▼
   Socket.IO room stream:<id>
           │
           ▼
   Every connected browser
```

### 9.3 A 1:1 hint

```text
BullMQ worker
  │ publishToUser(userId, "hint_ready", ...)
  ▼
Redis emitter → room user:<userId>
  ▼
All sockets of that user (tabs/devices)
```

The hint is **not** written to `stream_events`, so it is not replayed to other viewers or in VOD.

---

## 10. Failure isolation

| If this fails | What still works | What breaks |
|---|---|---|
| PostgreSQL | Very little; most routes need it | Auth, streams, challenges, submissions, studio |
| Redis | Some reads from DB may work | Socket.IO adapter/emitter, live viewer counts, rate limits (fail open), refresh-token checks, BullMQ |
| API process | Video playback may continue if HLS is already written | New REST calls, AI worker, new chat, challenge triggers |
| WS process | REST and video still work | Live events, presence counts, reconnect snapshots |
| Sandbox | Browsing, video, chat | Run/Submit code |
| Gemini | Static hints still work | AI-quality hints, AI test-case generation |
| Cloudinary | Local upload fallback | CDN-hosted thumbnails |
| Nginx/RTMP | Existing VOD files may still play | New live video, new recordings |
| Caddy | Nothing from the public domain | All HTTP/WS/HLS via the domain |

### A subtle one: API down means AI down

`initAIWorker()` is called inside `api-server.ts`. There is no separate worker deployment. If the API container is unhealthy, queued AI jobs wait.

---

## 11. Design trade-offs (honest version)

| Decision | Benefit | Cost |
|---|---|---|
| Separate API and WS | Independent scaling; clean HTTP vs socket concerns | Two processes, Redis dependency, more deployment complexity |
| Redis pub/sub between them | No service discovery or direct RPC | Events are fire-and-forget; no delivery guarantee |
| Native Nginx HLS | Low CPU, no transcoding for live | Higher latency than WebRTC; segment-based |
| One Postgres | Simple transactions and joins | Single primary; no sharding |
| Sandbox as a service with Docker socket | Flexible language images; simple MVP | Host-level privilege; path-parity issues; no microVM isolation |
| AI in the API process | Fewer containers | API restart interrupts workers; no independent scaling |
| Polling leaderboard every 5 s | Simple and robust | Not truly real-time; extra requests |
| localStorage JWT | Easy SPA auth | XSS exposure; logout cannot revoke access token |

---

## 12. Common confusions

### "Caddy proxies RTMP too, right?"

No. Caddy handles HTTP/HTTPS only. OBS connects directly to port `1935` on the media server. Caddy serves the HLS **files** over HTTPS.

### "The API container serves `/hls`?"

In production, no. Caddy reads `/var/hls` directly. The API has a read-only `/var/hls` mount in Compose, but no route serves it.

### "The WS server is just a second API."

No. `ws-server.ts` creates an Express app with only `/health`; its real job is Socket.IO.

### "Redis is optional."

For browsing perhaps, but not for the live product: realtime fan-out, viewer counts, rate limits, refresh rotation, and the AI queue all depend on it.

### "The sandbox keeps code on disk."

It creates a temp directory per execution and removes it in `finally`. The sibling containers mount that directory read-only (except C++ compilation, which mounts read-write).

### "Caddy and the client Nginx are the same."

No. Caddy is the public TLS reverse proxy. The client container is an internal Nginx that serves static files and `index.html` for the SPA.

---

## 13. Key takeaways

1. The architecture is **event-driven at the edges, request/response in the middle**.
2. PostgreSQL is durable; Redis is the live nervous system.
3. Video bypasses the application servers.
4. The API/WS split is real and explains several bugs.
5. The sandbox is the largest trust boundary.
6. Production is a single-host Compose deployment, not a highly available cluster.
7. Caddy is the only public HTTP entry point in production.

---

## 14. Hinglish recap

Do bade hisse yaad rakho: **control plane** (API, WS, Postgres, Redis) aur **media plane** (OBS, Nginx, HLS files, Caddy). Browser sirf Caddy se baat karta hai; video files Caddy disk se serve karta hai. API aur WS alag processes hain, isliye broadcast ke liye Redis emitter use hota hai. Sandbox host Docker socket se sibling containers banata hai — yeh sabse bada security assumption hai. Production single host hai, high-availability cluster nahi.

---

## 15. Sources

- [`docker-compose.yml`](../../docker-compose.yml)
- [`docker-compose.prod.yml`](../../docker-compose.prod.yml)
- [`Caddyfile`](../../Caddyfile)
- [`server/src/api-server.ts`](../../server/src/api-server.ts)
- [`server/src/ws-server.ts`](../../server/src/ws-server.ts)
- [`server/src/config.ts`](../../server/src/config.ts)
- [`server/src/lib/socket.ts`](../../server/src/lib/socket.ts)
- [`server/src/lib/redis.ts`](../../server/src/lib/redis.ts)
- [`sandbox/src/index.ts`](../../sandbox/src/index.ts)
- [`media-server/nginx.prod.conf`](../../media-server/nginx.prod.conf)
- [`client/Dockerfile`](../../client/Dockerfile)

---

**Previous:** [`01_WHAT_IS_DEVCAST.md`](01_WHAT_IS_DEVCAST.md) · **Next:** [`03_REPOSITORY_TOUR.md`](03_REPOSITORY_TOUR.md)
