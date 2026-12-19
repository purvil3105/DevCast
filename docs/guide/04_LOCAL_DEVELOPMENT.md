# 04 — Local Development

> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602`
> **Read this after:** [`03_REPOSITORY_TOUR.md`](03_REPOSITORY_TOUR.md)

This guide explains how the repository is *designed* to run. It does **not** claim that every path was executed. The "What was not tested" section is important.

---

## 1. Prerequisites

| Tool | Version used by the project | Why |
|---|---|---|
| Node.js | 20 (Dockerfiles and CI) | Server, sandbox, client build |
| npm | Workspaces support | Root workspace install |
| Docker Engine / Docker Desktop | Any recent version with Compose v2 | Postgres, Redis, media server, isolated code execution |
| OBS Studio | Any recent version | Only if you want to publish a real live stream |
| FFmpeg | Installed in the media container | VOD transcoding; not needed on the host for Docker setup |

Optional external accounts:

- Google Gemini API key for real AI hints.
- Cloudinary account for CDN thumbnails. Without it, uploads fall back to local files.

---

## 2. Environment files (read the names, not the secrets)

The repository expects:

| File | Used by | Committed? |
|---|---|---|
| `.env` at repo root | `server/src/config.ts` loads `path.resolve(__dirname, '../../.env')`; seed loads the same | **No** |
| `client/.env` | Vite `import.meta.env` | **No** |
| `.env.example` | Template | Yes |
| `.env.prod.example` | Production template | Yes |

**Never print or commit `.env`.** Use the examples to create your own values.

Minimum variables for local API/WS:

```env
DATABASE_URL=postgresql://devcast:devcast_dev@localhost:5432/devcast?schema=public
REDIS_URL=redis://localhost:6379
JWT_SECRET=<at-least-32-random-characters>
PORT=3000
WS_PORT=3001
NODE_ENV=development
CORS_ORIGIN=http://localhost:5173
SANDBOX_URL=http://localhost:4000
```

Optional:

```env
GEMINI_API_KEY=
GEMINI_MODEL=gemini-2.0-flash
CLOUDINARY_CLOUD_NAME=
CLOUDINARY_API_KEY=
CLOUDINARY_API_SECRET=
INTERNAL_API_SECRET=dev-internal-secret-change-me
```

For the Vite dev server, `client/.env` can be:

```env
VITE_API_URL=
VITE_WS_URL=
```

Empty values make the client use same-origin requests, which Vite proxies to `3000` and `3001`. If you instead want absolute URLs, set `http://localhost:3000` and `ws://localhost:3001`.

### Config validation facts

- `DATABASE_URL` and `JWT_SECRET` are **required**; the server exits if missing.
- In production, `JWT_SECRET` must be at least 32 characters and not a known default.
- In production, `INTERNAL_API_SECRET` is required.
- Without `GEMINI_API_KEY`, the server warns and uses static fallback hints.
- Without all three Cloudinary values, thumbnail uploads use the local fallback.

---

## 3. Two ways to run

### Option A — Recommended: infrastructure in Docker, app processes on the host

This avoids the development Compose API container, which **reseeds the database on every start**.

```text
┌──────────────────────────────┐
│ Docker Compose               │
│  postgres :5432              │
│  redis    :6379              │
│  rtmp     :1935, :8080       │
└──────────────┬───────────────┘
               │ localhost
               ▼
┌──────────────────────────────┐
│ Host processes               │
│  API      :3000              │
│  WS       :3001              │
│  Sandbox  :4000              │
│  Vite     :5173              │
└──────────────────────────────┘
```

Commands:

```bash
# 1. Install workspace dependencies once
npm install

# 2. Start only the infrastructure containers
docker compose up -d postgres redis rtmp

# 3. Start API, WS, sandbox, and Vite together
npm run dev
```

What `npm run dev` does:

```text
concurrently
├─ npm run dev -w server   → tsx watch api-server.ts + tsx watch ws-server.ts
├─ npm run dev -w sandbox  → tsx watch sandbox/src/index.ts
└─ npm run dev -w client   → vite
```

The host-run sandbox can use the host's Docker CLI and host temp directories, which avoids the container path-parity problem described later.

Then open **http://localhost:5173**.

### Option B — Everything in Docker

```bash
docker compose up --build
```

Then open **http://localhost**.

**Warning:** the development `api` service command is:

```text
npx prisma db push && npm run db:seed && npm run start:api
```

That means every API container start **deletes and recreates all data** through the seed. Do not use this option if you care about local data.

### Option C — Build the server locally

```bash
npm run build -w server
npm run start:api -w server
npm run start:ws -w server
```

The sandbox and client are separate:

```bash
npm run build -w sandbox
npm run start -w sandbox

npm run build -w client
npm run preview -w client
```

---

## 4. Ports and URLs

| URL | What |
|---|---|
| `http://localhost:5173` | Vite dev server |
| `http://localhost:3000` | API root (JSON hint) |
| `http://localhost:3000/api/health` | API health |
| `http://localhost:3001/health` | WS health (HTTP, not socket) |
| `http://localhost:4000/health` | Sandbox health |
| `http://localhost:8080/hls/<streamKey>.m3u8` | Development HLS |
| `rtmp://localhost:1935/live` | OBS ingest |
| `http://localhost` | Client container (Docker mode) |
| `postgresql://localhost:5432/devcast` | Development database |
| `redis://localhost:6379` | Development Redis |

---

## 5. Seed data and demo accounts

`server/prisma/seed.ts` creates:

- 1 instructor: `instructor@devcast.io` — Sarah Drasner
- 6 viewers: `viewer@devcast.io` (Alex), `maya@`, `jordan@`, `priya@`, `diego@`, `lena@devcast.io`
- Password for **all** seed accounts: `password123`
- 3 courses, 7 challenges (JavaScript, Python, TypeScript), 8 streams, 7 challenge sessions, 23 submissions

These are demo credentials. Never reuse them in production.

**Seed is destructive.** It deletes in FK-safe order:

```text
leaderboardEntry → submission → streamEvent → challengeSession
→ challenge → stream → course → user
```

Then inserts fresh data.

---

## 6. First-run verification

Run these only after the relevant service is up.

```bash
# API
curl http://localhost:3000/api/health

# WS server
curl http://localhost:3001/health

# Sandbox
curl http://localhost:4000/health

# API root
curl http://localhost:3000/
```

Expected shapes (from code):

```json
{"status":"ok","timestamp":"..."}                     // API /api/health
{"status":"ok","timestamp":"..."}                     // WS /health
{"status":"ok","service":"sandbox","timestamp":"..."} // sandbox /health
{"service":"DevCast API","version":"1.0.0","status":"ok","hint":"..."}
```

Then:

1. Open `/signup`, create a viewer or instructor.
2. Log in.
3. If instructor: create a stream, open it, press **Go Live**.
4. In OBS: server `rtmp://localhost:1935/live`, stream key copied from the stream room.
5. Open `http://localhost:8080/hls/<streamKey>.m3u8` — it should eventually return a playlist after OBS publishes.
6. In a second browser profile, log in as a viewer and open the stream.
7. Trigger a challenge and submit code.

> HLS playlists only exist while Nginx is receiving a stream. Before OBS publishes, a 404 is expected.

---

## 7. OBS settings

| Setting | Value |
|---|---|
| Service | Custom |
| Server | `rtmp://localhost:1935/live` |
| Stream key | The 64-character `streamKey` from `GET /api/streams/:id` (owner only) |
| Encoder | x264 or hardware |
| Keyframe interval | 1 second is recommended by the low-latency design |
| Output | 720p is a sensible local default; the production VOD transcode targets 720p |

The stream must exist in the database and must not be `ENDED`. `on_publish` rejects an unknown or ended key.

---

## 8. What each process needs

```text
API
├─ PostgreSQL
├─ Redis
├─ Sandbox (only for run/submit)
├─ Gemini (optional)
└─ Cloudinary (optional)

WS
├─ PostgreSQL (snapshot fallback, peak viewers)
└─ Redis (adapter, emitter, viewer counts)

Sandbox
├─ Docker daemon socket
├─ Docker CLI
└─ network access to pull gcc:13, python:3.11-alpine, node:20-alpine

Media server
├─ API (RTMP auth/done webhooks)
├─ writable HLS/recordings volume
└─ FFmpeg (for VOD)
```

---

## 9. Troubleshooting

| Symptom | Likely cause | Check / fix |
|---|---|---|
| API exits immediately | Missing `DATABASE_URL` or `JWT_SECRET` | `server/src/config.ts` fail-fast; fill `.env` |
| API cannot reach Postgres | Wrong host in `DATABASE_URL` | Use `localhost` for host process, `postgres` inside Compose |
| CORS error in browser | `CORS_ORIGIN` does not match the page origin | Vite is `http://localhost:5173`; Docker client is `http://localhost` |
| Socket.IO connects to wrong port | `VITE_WS_URL` baked incorrectly or empty in Docker | Docker dev uses `ws://localhost:3001`; Vite empty means same-origin proxy |
| WebSocket 401 | No token or expired token | Log in again; `useSocket` reads `devcast_token` |
| HLS 404 in dev | OBS is not publishing, or wrong stream key | Check Nginx logs; verify `/tmp/hls/<key>.m3u8` inside the container |
| HLS 404 in production | Caddy root or prefix strip mismatch | Caddy `/hls/*` → `/var/hls/live` with `/hls` stripped |
| RTMP auth always fails on Linux | `host.docker.internal` is not defined by default | Add `extra_hosts: ["host.docker.internal:host-gateway"]` to the `rtmp` service (not present in the repo) |
| RTMP auth fails in Docker Desktop | API is not running on host port 3000 | Start API or use Compose `api` |
| VOD never appears in dev | Dev Nginx calls `/etc/nginx/s3_upload.sh`, but the image does not copy it | Use the production config/script, or accept that dev VOD is broken |
| Code execution fails | Sandbox cannot use Docker, or images are not pulled | Check `docker ps`, `docker pull gcc:13`, etc. |
| Code execution fails only in Compose | Sandbox temp path inside container is not the same path on the host | Production mounts `/opt/devcast/data/sandbox-tmp:/tmp`; development does not |
| AI hint is generic | No Gemini key, circuit open, invalid output, or validation fallback | Check API logs; static hint is expected fallback |
| Thumbnail upload 400 | File > 5 MB or wrong MIME type | Use PNG/JPG/WEBP/GIF ≤ 5 MB |
| Login works but data disappears after restart | Development Compose reseeded the DB | Stop using the Compose `api` service for persistent data |
| Password change fails with "at least 8 characters" | Client checks 6, server checks 8 | Use ≥ 8 characters; see `12` |
| "Session is invalid" when creating a course | JWT user no longer exists after reseed | Log out and log in again |

---

## 10. Destructive commands (read before running)

| Command | Effect |
|---|---|
| `docker compose up` | API service runs `db push` + full seed on every start |
| `npm run db:seed` | Deletes all rows in 8 tables, then inserts demo data |
| `npm run db:push` | Applies schema changes without a migration file |
| `npx tsx server/scripts/clear-streams.ts` | Deletes stream-related rows; inspect the script first |
| `docker compose down -v` | Deletes named volumes, including `pgdata` in development |
| `docker system prune` | Can delete images/volumes used by the sandbox and database |

**Safe local reset (development only):**

```bash
# Stop services
docker compose down

# Optional: delete only the development database volume
docker compose down -v

# Recreate and reseed (destructive)
docker compose up -d
```

Do not run the last step against a database you care about.

---

## 11. What was not tested while writing this guide

The following were **not** executed:

- `npm install`
- `docker compose up`
- a real OBS publish
- HLS playback in a browser
- a submission through the sandbox
- a Gemini call
- the production Compose stack
- Caddy TLS issuance
- any load, latency, or security test

Everything in this guide is based on static inspection. Treat runtime-specific statements as expectations, not verified results.

---

## 12. Common confusions

### "Do I need Docker if I run `npm run dev`?"

Yes, for PostgreSQL and Redis at minimum. For code execution, the host also needs Docker because the sandbox calls `docker run`. For video, you need the Nginx media container.

### "Why does the API keep reseeding?"

Because the Compose command explicitly includes `npm run db:seed`. It is convenient for a demo and hostile to persistent local data.

### "Why is there no Caddy locally?"

Development uses Vite's proxy or direct ports. Caddy is a production convenience for one-origin HTTPS. You can add it locally, but it is not part of the provided dev topology.

### "Should `client/.env` contain server secrets?"

No. Only `VITE_*` values belong there. Anything prefixed with `VITE_` is embedded in the browser bundle.

### "Can I open the API from another device on my LAN?"

Vite uses `host: true`, but the API/WS CORS settings and absolute URLs may still block it. Change `CORS_ORIGIN`, `VITE_API_URL`, and `VITE_WS_URL` consistently.

### "Is `db push` a migration?"

No. It makes the database match the schema directly. There is no SQL history to review or roll back.

---

## 13. Key takeaways

1. The safe local flow is **infra in Docker + app processes on the host**.
2. The all-in-one Compose flow works, but it reseeds on every API start.
3. Node 20 matches the Dockerfiles and CI.
4. OBS publishes to `rtmp://localhost:1935/live` with the stream key.
5. HLS exists only after OBS publishes.
6. Development VOD is broken by a missing script copy; production has a different script.
7. The sandbox needs Docker and internet access for images.
8. No runtime verification was performed for this guide.

---

## 14. Hinglish recap

Local setup ke do tarike hain. Sabse safe: Postgres/Redis/RTMP Docker me chalao, baaki `npm run dev` se host par. Doosra: `docker compose up`, lekin usme API har start par database **delete karke seed** karta hai. OBS me server `rtmp://localhost:1935/live` aur stream key dalo. HLS tabhi milega jab OBS publish kar raha ho. Sandbox ko Docker chahiye. `.env` kabhi print/commit mat karo. `db:seed`, `db:push`, aur `down -v` destructive hain.

---

## 15. Sources

- [`README.md`](../../README.md)
- [`package.json`](../../package.json)
- [`docker-compose.yml`](../../docker-compose.yml)
- [`server/src/config.ts`](../../server/src/config.ts)
- [`server/prisma/seed.ts`](../../server/prisma/seed.ts)
- [`client/vite.config.ts`](../../client/vite.config.ts)
- [`client/src/lib/api.ts`](../../client/src/lib/api.ts)
- [`media-server/nginx.conf`](../../media-server/nginx.conf)
- [`media-server/Dockerfile`](../../media-server/Dockerfile)
- [`\.env.example`](../../.env.example)
- [`\.env.prod.example`](../../.env.prod.example)

---

**Previous:** [`03_REPOSITORY_TOUR.md`](03_REPOSITORY_TOUR.md) · **Next:** [`05_REQUEST_AND_DATA_FLOW.md`](05_REQUEST_AND_DATA_FLOW.md)
