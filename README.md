# DevCast — Interactive Live Learning & Creator Studio Platform

[![React](https://img.shields.io/badge/React-19-61DAFB?logo=react&logoColor=black)](https://react.dev/)
[![TypeScript](https://img.shields.io/badge/TypeScript-5.x-3178C6?logo=typescript&logoColor=white)](https://www.typescriptlang.org/)
[![Node.js](https://img.shields.io/badge/Node.js-20.x-339933?logo=nodedotjs&logoColor=white)](https://nodejs.org/)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white)](https://www.postgresql.org/)
[![Redis](https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white)](https://redis.io/)
[![Docker](https://img.shields.io/badge/Docker-Production_Compose-2496ED?logo=docker&logoColor=white)](https://www.docker.com/)
[![Caddy](https://img.shields.io/badge/Caddy-2.x_Auto_HTTPS-1F88C0?logo=caddy&logoColor=white)](https://caddyserver.com/)
[![Google Gemini](https://img.shields.io/badge/AI-Google_Gemini_3.6-8E75B2?logo=google&logoColor=white)](https://ai.google.dev/)
[![Cloudinary](https://img.shields.io/badge/Media-Cloudinary_CDN-3448C5?logo=cloudinary&logoColor=white)](https://cloudinary.com/)

DevCast is an interactive live broadcasting and developer education platform. Instructors stream live coding sessions directly from OBS Studio via RTMP, while viewers watch low-latency synchronized HLS video, chat in real time, solve live in-stream programming challenges inside an integrated Monaco editor, and receive automated sandbox evaluation alongside contextual Google Gemini AI hints.

Instructors get a dedicated **Creator Studio**—a lightweight real-time telemetry cockpit tracking live concurrent viewers, session duration, chat velocity, and challenge solve rates without external data pipelines.

---

## Visual Showcase

### 1. Landing Page & Platform Overview
Modern, interactive marketing portal with live session highlights, platform features, and real-time community activity feeds.
![DevCast Landing Page](docs/screenshots/landing-hero.png)

### 2. Live Broadcast Room & Interactive Workspace
Low-latency HLS video player with audio-reactive indicators, live chat with emoji reactions, and synchronized code challenge workspace.
![DevCast Stream Room](docs/screenshots/stream-room.png)

### 3. Live Sessions & Course Catalog
Discover on-air, scheduled, and recorded sessions with Cloudinary-optimized thumbnails, topic tags, and instructor profiles.
![DevCast Live Sessions Catalog](docs/screenshots/live-sessions.png)

### 4. Developer Authentication & Live Feed Simulator
Split-screen authentication interface featuring interactive mock terminal output and audio feed visualization.
![DevCast Authentication](docs/screenshots/login-auth.png)

### 5. Profile & Channel Settings
Comprehensive account settings with display name and email management, role assignment, and system-wide Dark/Light mode toggle.
![DevCast Settings](docs/screenshots/settings-profile.png)

---

## Key Features

### 1. Ultra-Low Latency RTMP & HLS Video Pipeline
- **Real-Time Video Delivery:** Slashed end-to-end video delay from 30+ seconds to **~2.5–3.5 seconds** by synchronizing 1-second OBS keyframes, tuning Nginx HLS fragment packaging (`hls_fragment 1s`, `hls_playlist_length 4s`), and implementing client-side live-sync catch-up playback (`maxLiveSyncPlaybackRate: 1.15`).
- **Cryptographic Webhook Ingest:** Nginx RTMP authenticates broadcasters against the API server via `on_publish` and automatically finalizes sessions and tears down playback via `on_publish_done`.
- **Zero-CPU Pass-Through Packaging:** Uses native Nginx remuxing to package RTMP into HLS chunks with negligible server CPU overhead.

### 2. Instructor Creator Studio & Telemetry
- **Studio Overview (`/studio`):** Channel-wide reach metrics (all-time broadcasts, cumulative peak views, average concurrent viewers, and learner submission volume).
- **Live Monitor Panel:** Real-time WebSocket telemetry for on-air streams: live concurrent viewer counters, ticking duration stopwatch, chat message velocity, and incoming submission counters with automatic standby mode when offline.
- **Conditional Peak Tracking:** In-memory WebSocket counter with non-blocking, conditional database flushing (`prisma.stream.updateMany` with `{ peakViewers: { lt: count } }`) to eliminate database write contention.
- **Stream History & Analytics (`/studio/streams`):** Filterable, paginated audit of broadcasts with per-challenge solve rates, submission counts, and execution metrics.

### 3. Interactive In-Stream Coding Challenges
- **Synchronized Countdown Timers:** Instructors launch live coding challenges that activate simultaneously for all connected viewers.
- **In-Browser Monaco Editor:** Full-featured code editor with syntax highlighting for JavaScript, TypeScript, and Python.
- **Pre-Submission Test Runner:** Learners can run their code against visible unit test cases inside the browser before submitting their final solution.

### 4. Isolated Code Execution Sandbox
- **Dedicated Containerized Sandbox (`sandbox:4000`):** Isolated microservice that evaluates code against automated test cases.
- **Resource & Timeout Quotas:** Enforces memory caps, process isolation, and CPU execution time limits (10s timeout) to prevent runaway scripts.

### 5. Asynchronous AI Evaluation (Google Gemini)
- **AI Test Suite Generation:** Instructors can automatically generate comprehensive edge-case test suites and starter templates from plain English problem statements.
- **Non-Blocking Asynchronous Hints:** Background BullMQ worker queues dispatch code submissions to Google Gemini to produce targeted, contextual hints without revealing full solutions.

### 6. Cloud Media Storage (Cloudinary)
- **Global Thumbnail CDN:** Stream thumbnails upload directly to Cloudinary with automated resizing (1280x720) and global CDN caching.
- **Resilient Fallback:** Automatically falls back to local storage and styled gradient cards if cloud credentials are not supplied.

---

## Architecture Overview

```
                      ┌──────────────────────────────────────────────┐
                      │             OBS / RTMP Broadcaster           │
                      └──────────────────────┬───────────────────────┘
                                             │ RTMP (port 1935)
                                             ▼
                      ┌──────────────────────────────────────────────┐
                      │          Nginx RTMP Media Server             │
                      │  - RTMP Stream Ingest (1935)                 │
                      │  - HLS 1s Fragment Delivery (/var/hls/live)  │
                      │  - on_publish & on_publish_done webhooks     │
                      └──────┬───────────────────────────────┬───────┘
                             │                               │
                Auth / Done  │ Webhooks                      │ Live HLS Chunks
                             ▼                               ▼
                      ┌──────────────────────────────────────────────┐
                      │             Caddy 2 Reverse Proxy            │
                      │  - Automatic TLS / Let's Encrypt (Port 443)  │
                      │  - /api/*       -> Express REST (3000)       │
                      │  - /socket.io/* -> WebSocket Server (3001)   │
                      │  - /hls/*       -> Shared Live HLS Chunks    │
                      │  - /vod/*       -> Shared VOD Directory      │
                      │  - /uploads/*   -> API Static Uploads        │
                      │  - /*           -> React SPA (Client:80)     │
                      └──────┬───────────────────────────────┬───────┘
                             │                               │
                             ▼                               ▼
┌──────────────────────────────────────────────┐    ┌────────────────────────────────────────┐
│               API & WS BACKEND               │    │           CLIENT (React 19 + Vite)     │
│  - REST API (Port 3000): Auth, Studio, VOD   │    │  - VideoPlayer (HLS.js Live-Sync)      │
│  - WebSocket (Port 3001): Room Telemetry     │◄───┤  - Monaco Editor + Live Test Runner    │
│  - BullMQ Worker: Google Gemini AI Tasks     │    │  - Creator Studio Telemetry Cockpit    │
└──────┬──────────────────────┬────────────────┘    │  - Dual Theme (Dark/Light Mode)        │
       │                      │                     └────────────────────────────────────────┘
       ▼                      ▼
┌──────────────┐      ┌──────────────┐              ┌────────────────────────────────────────┐
│  PostgreSQL  │      │    Redis 7   │              │             SANDBOX SERVICE            │
│  Version 16  │      │ Queue/PubSub │              │  - Isolated Code Runner (Port 4000)    │
└──────────────┘      └──────────────┘              └────────────────────────────────────────┘
```

---

## Tech Stack

| Layer | Technologies |
|---|---|
| **Frontend** | React 19, TypeScript, Vite, Monaco Editor (`@monaco-editor/react`), HLS.js, Socket.IO Client, Lucide Icons |
| **Backend API** | Node.js, Express, TypeScript, Prisma ORM, BullMQ, JWT, Multer, Helmet, CORS |
| **WebSocket Engine** | Socket.IO with Redis Adapter (horizontal scale-out support) |
| **Media Server** | Nginx RTMP Module (`libnginx-mod-rtmp`) with custom HLS 1s packaging |
| **Code Sandbox** | Node.js isolated execution microservice (Port 4000) |
| **Database** | PostgreSQL 16 (Neon Serverless or containerized PostgreSQL) |
| **Cache & Queue** | Redis 7 (Upstash or containerized Redis Alpine) |
| **AI Integration** | Google Gemini API (`gemini-1.5-flash` / `gemini-3.6-flash`) |
| **Media Storage** | Cloudinary API & Global CDN |
| **Reverse Proxy** | Caddy 2 with automated Let's Encrypt SSL/TLS certificates |
| **Containerization** | Docker, Docker Compose (multi-stage production builds) |

---

## Project Structure

```
DevCast/
├── client/                         # Frontend React 19 + Vite single-page application
│   ├── src/
│   │   ├── components/             # Reusable UI components
│   │   │   ├── dashboard/          # Role-based dashboards (InstructorDashboard, ViewerDashboard)
│   │   │   ├── studio/             # Creator Studio widgets (StatCard, LiveMonitor, StreamTable)
│   │   │   ├── ui/                 # Atomic design tokens (Badge, StatCard, EmptyState, SectionHeading)
│   │   │   ├── CreateStreamModal.tsx# Stream creation modal with thumbnail upload
│   │   │   ├── StreamCard.tsx      # Stream discovery card with fallback gradients
│   │   │   └── VideoPlayer.tsx     # Low-latency HLS.js player with catchup rate & teardown
│   │   ├── pages/                  # Top-level route pages
│   │   │   ├── studio/             # StudioOverview, StreamHistory, StreamDetail
│   │   │   ├── HomePage.tsx        # Dynamic dashboard dispatcher
│   │   │   ├── StreamPage.tsx      # Interactive broadcast room & student IDE workspace
│   │   │   ├── ChallengesPage.tsx  # Practice problem catalog
│   │   │   ├── LeaderboardsPage.tsx# Real-time challenge leaderboards
│   │   │   ├── SettingsPage.tsx    # User profile, display name, and preferences
│   │   │   └── LoginPage.tsx       # Authentication with live feed simulator
│   │   ├── hooks/                  # Custom hooks (useSocket, useStreamState)
│   │   └── lib/                    # API client (Axios), date formatters, auth tokens
│   ├── public/                     # Static brand assets (icons, glyphs, logos)
│   └── vite.config.ts              # Vite configuration with proxy rules
├── server/                         # Backend API & real-time services
│   ├── prisma/
│   │   ├── schema.prisma           # Relational schema (Users, Streams, Challenges, Submissions)
│   │   └── seed.ts                 # Database seeder with sample courses & challenges
│   └── src/
│       ├── api-server.ts           # Express REST API, security middleware & AI worker initializer
│       ├── ws-server.ts            # Socket.IO WebSocket server with Redis adapter
│       ├── config.ts               # Environment validation & fail-fast configuration
│       ├── routes/
│       │   ├── auth.ts             # JWT authentication, login, register, profile
│       │   ├── streams.ts          # Stream lifecycle, go-live, and RTMP auth/done webhooks
│       │   ├── challenges.ts       # Challenge management & AI test generation
│       │   ├── submissions.ts      # Code execution dispatch & submission grading
│       │   ├── studio.ts           # Creator Studio analytics & metrics endpoints
│       │   ├── uploads.ts          # Cloudinary & local thumbnail upload handler
│       │   └── courses.ts          # Course catalog management
│       ├── services/               # ai-worker.ts (Gemini BullMQ worker), sandbox.ts (code runner)
│       └── lib/                    # Prisma client, Redis connections, Cloudinary client
├── media-server/                   # Nginx RTMP video pipeline
│   ├── Dockerfile                  # Debian Bookworm image with libnginx-mod-rtmp & FFmpeg
│   ├── nginx.conf                  # Local development RTMP + HLS configuration
│   ├── nginx.prod.conf             # Production low-latency HLS configuration (1s fragments)
│   └── vod_process.sh              # Post-stream FLV to VOD HLS transcoding script
├── sandbox/                        # Code execution sandbox microservice
│   ├── Dockerfile                  # Multi-language execution container
│   └── src/                        # Runner service handling execution limits
├── docs/                           # Documentation & visual assets
│   └── screenshots/                # Showcase images referenced in README
├── Caddyfile                       # Caddy reverse proxy configuration with auto-SSL
├── docker-compose.yml              # Local multi-container development topology
├── docker-compose.prod.yml         # Self-hosted production deployment topology
└── deploy_plan.md                  # Comprehensive cloud deployment reference
```

---

## Local Development Setup

### Prerequisites
- **Node.js**: v20 or higher
- **Docker & Docker Compose**: For running PostgreSQL, Redis, and Nginx RTMP locally

### 1. Clone the Repository
```bash
git clone https://github.com/purvil3105/DevCast.git
cd DevCast
```

### 2. Configure Environment Variables
Copy `.env.example` to `.env` in both the root and server directories:
```bash
cp .env.example .env
cp .env.example server/.env
```

Ensure your `.env` contains:
```env
# Database & Cache
DATABASE_URL="postgresql://devcast:devcast_dev@localhost:5432/devcast"
REDIS_URL="redis://localhost:6379"

# Security
JWT_SECRET="devcast-dev-secret-change-in-production"
INTERNAL_API_SECRET="dev-internal-secret-change-me"

# Google Gemini AI
GEMINI_API_KEY="your_google_gemini_api_key_here"
GEMINI_MODEL="gemini-1.5-flash"

# Cloudinary (Optional - leave blank for local storage fallback)
CLOUDINARY_CLOUD_NAME=""
CLOUDINARY_API_KEY=""
CLOUDINARY_API_SECRET=""

# Ports & Origins
PORT=3000
WS_PORT=3001
CORS_ORIGIN="http://localhost:5173"
WS_PUBLIC_URL="ws://localhost:3001"
SANDBOX_URL="http://localhost:4000"
```

### 3. Start Infrastructure Containers
Start PostgreSQL, Redis, and the Nginx RTMP media server:
```bash
docker compose up -d postgres redis rtmp
```

### 4. Push Database Schema & Seed Data
```bash
# Push Prisma schema to Postgres
npm run db:push -w server

# Seed demo instructors, learners, courses, and challenges
npm run db:seed -w server
```

### 5. Launch All Services
Run all four application tiers concurrently in development mode:
```bash
npm run dev
```

| Service | Address | Purpose |
|---|---|---|
| **Client Frontend** | `http://localhost:5173` | React 19 SPA (Vite dev server) |
| **REST API Server** | `http://localhost:3000` | Express API, auth, and BullMQ worker |
| **WebSocket Server** | `ws://localhost:3001` | Real-time chat, telemetry, and room events |
| **Code Sandbox** | `http://localhost:4000` | Isolated code execution engine |
| **RTMP Ingestion** | `rtmp://localhost:1935/live` | OBS Studio broadcast endpoint |
| **HLS Stream Output**| `http://localhost:8080/hls` | Local live video segments |

---

## Demo Accounts

| Role | Email | Password | Permissions |
|---|---|---|---|
| **Instructor** | `instructor@devcast.io` | `password123` | Creator Studio, Broadcast Controls, Challenge Triggering, AI Test Generation |
| **Viewer** | `viewer@devcast.io` | `password123` | Learner Dashboard, Live Streams, In-Browser IDE, Practice Problems, Leaderboards |

---

## Streaming with OBS Studio (Low-Latency Setup)

To achieve **~2.5–3.5 second latency**, configure OBS Studio with the following parameters:

1. Log in to DevCast as an **Instructor** (`instructor@devcast.io`).
2. Navigate to **Creator Studio** or **Live Sessions** and click **Create Stream**.
3. Copy your unique **Stream Key** from the stream room console.
4. In **OBS Studio**, open **Settings**:
   - **Stream**:
     - **Service:** `Custom...`
     - **Server:** `rtmp://localhost:1935/live` (or your production domain `rtmp://your-domain.com/live`)
     - **Stream Key:** `[Paste your stream key]`
   - **Output (Set Output Mode to Advanced)**:
     - **Rate Control:** `CBR`
     - **Bitrate:** `2500–3500 Kbps`
     - **Keyframe Interval:** **`1 s`** *(Critical: forces 1s segment slicing)*
     - **CPU Usage Preset:** `veryfast` (x264) or `P4 / Low Latency` (NVENC)
     - **Profile:** `baseline` or `main`
     - **Tune:** `zerolatency` *(Critical: eliminates frame lookahead buffering)*
5. Click **Start Streaming** in OBS.
6. The Nginx media server authenticates your key with the API via `on_publish` and begins writing 1-second HLS fragments.
7. Click **Go Live** on the DevCast console to broadcast to all connected viewers.
8. When finished, stopping OBS automatically triggers `on_publish_done`, ending the stream and tearing down viewer players.

---

## Self-Hosted Production Deployment (Azure / Linux VM)

DevCast includes an enterprise-grade, single-VM production Docker Compose setup (`docker-compose.prod.yml`) orchestrated with **Caddy** for automated SSL/TLS provisioning.

### 1. Azure VM Sizing Strategy
- **SKU:** `Standard_B2s` or `Standard_B2als_v2` (2 vCPU, 4 GiB RAM, burstable).
- **Disk:** Standard SSD (32–64 GB).
- **Network Security Group (NSG) Inbound Rules:**
  - `Port 22 (TCP)`: SSH Remote Management
  - `Port 80 (TCP)`: Caddy HTTP & ACME Let's Encrypt validation
  - `Port 443 (TCP/UDP)`: Secure HTTPS, REST API, WebSockets, and HTTP/3
  - `Port 1935 (TCP)`: RTMP Stream Ingestion from OBS Studio

### 2. Host Storage Directories
```bash
sudo mkdir -p /opt/devcast/data/{postgres,redis,hls/live,hls/vod,hls/recordings,uploads,sandbox-tmp}
sudo chmod -R 777 /opt/devcast/data
```

### 3. Production Environment File (`.env.prod`)
Create `.env.prod` in the project root:
```ini
DOMAIN=devcast-yourdomain.cloudapp.azure.com
POSTGRES_USER=devcast
POSTGRES_PASSWORD=your_secure_postgres_password
REDIS_PASSWORD=your_secure_redis_password
JWT_SECRET=your_random_64_char_jwt_secret
INTERNAL_API_SECRET=your_random_64_char_internal_secret
GEMINI_API_KEY=your_gemini_api_key
GEMINI_MODEL=gemini-1.5-flash
CLOUDINARY_CLOUD_NAME=your_cloudinary_name
CLOUDINARY_API_KEY=your_cloudinary_key
CLOUDINARY_API_SECRET=your_cloudinary_secret
```

### 4. Deploy with Docker Compose
```bash
# Link production environment
cp .env.prod .env

# Build and start all 8 production microservices
docker compose -f docker-compose.prod.yml up -d --build
```

### 5. Zero-Downtime Updates
When pulling updates from GitHub:
```bash
git pull origin main
docker compose -f docker-compose.prod.yml up -d --build rtmp api client caddy
```

---

## License

This project is licensed under the [MIT License](LICENSE).
