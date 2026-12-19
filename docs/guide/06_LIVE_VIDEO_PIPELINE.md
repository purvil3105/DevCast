# 06 — Live Video Pipeline

> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602`
> **Read this after:** [`05_REQUEST_AND_DATA_FLOW.md`](05_REQUEST_AND_DATA_FLOW.md)

This file follows one video frame from OBS to a viewer's browser, then follows the recording into VOD.

---

## 1. The pipeline in one diagram

```text
┌──────────────────┐
│  OBS Studio      │
│  encoder         │
└────────┬─────────┘
         │ RTMP publish
         │ rtmp://host:1935/live
         │ stream key = <64 hex chars>
         ▼
┌──────────────────────────────────────────────┐
│ Nginx with nginx-rtmp module                 │
│                                              │
│  1. on_publish ── HTTP POST ──► API          │
│       { name: <streamKey> }                  │
│       API 2xx = accept, non-2xx = reject     │
│                                              │
│  2. live remux (no transcode)                │
│       RTMP ──► HLS segments                  │
│       hls_fragment 1s                        │
│       hls_playlist_length 4s                 │
│                                              │
│  3. record all ──► FLV file                  │
│                                              │
│  4. on_publish_done ── HTTP POST ──► API     │
└───────┬───────────────────────┬──────────────┘
        │ writes                │ writes
        ▼                       ▼
┌──────────────────┐   ┌──────────────────────┐
│ HLS directory    │   │ recordings directory │
│ dev: /tmp/hls    │   │ dev: /tmp/recordings │
│ prod: /var/hls/  │   │ prod: /var/hls/      │
│       live       │   │       recordings     │
└────────┬─────────┘   └──────────┬───────────┘
         │ HTTP                   │ exec_record_done
         ▼                        ▼
┌──────────────────┐   ┌──────────────────────┐
│ Browser HLS.js   │   │ VOD script           │
│ fetches playlist │   │ FFmpeg → HLS VOD     │
│ + .ts segments   │   │ PATCH API vod-ready  │
└──────────────────┘   └──────────────────────┘
```

---

## 2. Who does what

| Stage | Component | Responsibility | Does **not** do |
|---|---|---|---|
| Capture / encode | OBS | Encode video, set keyframes, publish RTMP | Know about DevCast users |
| Ingest | Nginx RTMP | Accept/reject publish, remux to HLS, record FLV | Authenticate a user session |
| Publish auth | API `/rtmp/auth` | Check stream key exists and is not ended | Set stream status to LIVE |
| Status change | Browser → API `/go-live` | Set DB status, HLS URL, Redis session | Start the RTMP connection |
| Playback | Browser HLS.js | Fetch playlist/segments, buffer, catch up | Talk to Express for video bytes |
| Production delivery | Caddy | Serve `/hls/*` and `/vod/*` from disk | Proxy RTMP |
| VOD | `vod_process.sh` + FFmpeg | Transcode recording, notify API | Serve the files itself |
| VOD delivery | Caddy | Serve `/vod/*` from disk | Transcode |

**Key separation:** live video does not flow through the API or the WS server. Only metadata, auth callbacks, and HLS URLs flow through them.

---

## 3. RTMP publish authentication

### 3.1 Sequence

```text
OBS              Nginx                 API                    PostgreSQL
 │                 │                    │                         │
 │ RTMP connect    │                    │                         │
 ├────────────────►│                    │                         │
 │                 │ on_publish POST    │                         │
 │                 ├───────────────────►│                         │
 │                 │  name=<streamKey>  │ SELECT stream by key    │
 │                 │                    ├────────────────────────►│
 │                 │                    │◄────────────────────────┤
 │                 │                    │                         │
 │                 │                    │ checks:                 │
 │                 │                    │  - key exists           │
 │                 │                    │  - status != ENDED      │
 │                 │                    │  - instructor has no    │
 │                 │                    │    other LIVE stream    │
 │                 │◄───────────────────┤                         │
 │                 │ 200 OK / 403 / 409 │                         │
 │◄────────────────┤                    │                         │
 │ publish frames  │                    │                         │
```

### 3.2 Exact checks

`POST /api/streams/rtmp/auth`:

1. Read `req.body.name` (form-urlencoded).
2. If missing → `403 Missing stream key`.
3. Find `Stream` by `streamKey`.
4. If not found or `status === ENDED` → `403 Invalid or ended stream key`.
5. Find another `LIVE` stream owned by the same instructor, excluding this stream.
6. If one exists → `409 Instructor already has an active live stream`.
7. Otherwise → `200 OK`.

### 3.3 What it does **not** do

- It does not require the stream to be `SCHEDULED`. A stream already `LIVE` can re-authenticate.
- It does not set the stream to `LIVE`.
- It does not check that the API caller is OBS; the stream key is the only credential.
- It does not rate-limit attempts.
- It does not verify a course or user identity.

**Consequence:** OBS can publish to a `SCHEDULED` stream (auth allows it), and HLS files will be written, but viewers will not see it as live because the database status is still `SCHEDULED` and `hlsUrl` may be null. The instructor must still press **Go Live**.

### 3.4 Development callback address

```nginx
on_publish http://host.docker.internal:3000/api/streams/rtmp/auth;
on_publish_done http://host.docker.internal:3000/api/streams/rtmp/done;
```

`host.docker.internal` works on Docker Desktop (Windows/macOS). On a plain Linux Docker Engine it is not defined unless the service declares:

```yaml
extra_hosts:
  - "host.docker.internal:host-gateway"
```

The development Compose file does **not** declare it. On Linux, publish auth will fail to connect unless you add this yourself.

### 3.5 Production callback address

```nginx
on_publish http://api:3000/api/streams/rtmp/auth;
on_publish_done http://api:3000/api/streams/rtmp/done;
```

This uses Docker's internal DNS. The API must be healthy when OBS connects.

---

## 4. HLS packaging

### 4.1 Nginx settings

Both configs use:

```nginx
hls on;
hls_fragment 1s;
hls_playlist_length 4s;
hls_sync 100ms;
hls_continuous on;
hls_cleanup on;
```

| Setting | Meaning |
|---|---|
| `hls on` | Remux incoming RTMP into MPEG-TS segments and an `.m3u8` playlist |
| `1s` fragment | Each `.ts` segment targets ~1 second |
| `4s` playlist | The playlist keeps roughly 4 seconds of segments |
| `100ms` sync | Timestamp sync tolerance |
| `hls_continuous` | Keep sequence numbering continuous across publisher reconnects |
| `hls_cleanup` | Delete old segments on disk |

There is **no transcoding ladder**. One incoming bitrate produces one HLS variant. The player's quality menu will usually show "Only source quality available".

### 4.2 File locations

| Environment | HLS root | Playlist path | Segment path |
|---|---|---|---|
| Development | `/tmp/hls` | `/tmp/hls/<streamKey>.m3u8` | `/tmp/hls/<streamKey>-<n>.ts` |
| Production | `/var/hls/live` | `/var/hls/live/<streamKey>.m3u8` | `/var/hls/live/<streamKey>-<n>.ts` |

The filename is the RTMP stream name, which is the `streamKey`.

### 4.3 Playback paths

| Environment | Browser URL | Served by |
|---|---|---|
| Vite / host dev | `http://localhost:8080/hls/<streamKey>.m3u8` | Nginx HTTP server, `root /tmp` |
| Docker dev | same `:8080` | same |
| Production | `https://<domain>/hls/<streamKey>.m3u8` | Caddy `root /var/hls/live` + `uri strip_prefix /hls` |

### 4.4 HTTP CORS

Development Nginx adds:

```text
Access-Control-Allow-Origin: *
Access-Control-Allow-Methods: GET, OPTIONS
Cache-Control: no-cache
```

Production Caddy adds the same origin policy for `/hls/*` and a 24-hour cache for `/vod/*`.

---

## 5. Player behaviour

`client/src/components/VideoPlayer.tsx`:

```text
If Hls.isSupported():
  new Hls({
    enableWorker: true,
    lowLatencyMode: true,
    backBufferLength: 10,
    liveSyncDurationCount: 2,
    liveMaxLatencyDurationCount: 3,
    maxLiveSyncPlaybackRate: 1.15,
    liveDurationInfinity: true,
    manifestLoadingTimeOut: 4000,
    manifestLoadingMaxRetry: 3,
    levelLoadingTimeOut: 4000
  })
  hls.loadSource(effectiveUrl)
  hls.attachMedia(video)
  on MANIFEST_PARSED → build quality list → video.play()
  on FRAG_BUFFERED → mark playing
  on ERROR:
    NETWORK → hls.startLoad()
    MEDIA   → hls.recoverMediaError()
    other   → show error, destroy
Else if video.canPlayType('application/vnd.apple.mpegurl'):
  native HLS (Safari)
```

### URL rewriting

If the page is **not** on localhost and the HLS URL contains `localhost:8080/hls/`, it is rewritten to:

```text
<current origin>/hls/...
```

This makes a localhost URL work when the app is opened through a different host. It is a convenience, not a general URL normaliser.

### Player limitations

- No separate live/DVR timeline; it always shows a LIVE badge in the active-player branch.
- Single bitrate means the quality selector is mostly cosmetic.
- Autoplay is muted by default and may still be blocked; a "Click to play" overlay handles that.
- The player does not request a signed URL or token.

---

## 6. Latency: settings vs claims

### 6.1 What the code configures

| Layer | Setting | Effect |
|---|---|---|
| Nginx | 1 s fragments | Smaller download units |
| Nginx | 4 s playlist | Fewer segments buffered |
| Nginx | 100 ms sync | Timestamp alignment |
| HLS.js | `lowLatencyMode: true` | Low-latency playlist behaviour |
| HLS.js | `liveSyncDurationCount: 2` | Target ~2 segments from live edge |
| HLS.js | `maxLiveSyncPlaybackRate: 1.15` | Speed up slightly to catch up |
| HLS.js | 4 s manifest/level timeout | Fail fast |

### 6.2 What is missing

- No measurement harness.
- No latency metric in the database or dashboards.
- No guarantee of OBS keyframe interval; it is an encoder setting, not app code.
- No WebRTC/LL-HLS/CMAF path.
- No CDN.

### 6.3 Honest statement

> The project is **configured** for low-latency HLS. The README **claims** ~2.5–3.5 s end-to-end latency. This guide did **not** run a stream or measure latency, so the claim is unverified.

HLS latency also depends on the player's buffer, the encoder's keyframe interval, network RTT, playlist length, and device performance. A 4-second playlist alone does not guarantee a 3-second glass-to-glass latency.

---

## 7. Recording and VOD

### 7.1 Recording

Both configs record every published stream:

```nginx
record all;
record_path /tmp/recordings;      # dev
record_unique on;                 # prod: /var/hls/recordings

exec_record_done bash /etc/nginx/s3_upload.sh $path $name;   # dev
exec_record_done /etc/nginx/vod_process.sh $path $name;      # prod
```

`$path` is the FLV path; `$name` is the stream key.

### 7.2 Production VOD sequence

```text
OBS disconnects
  │
  ▼
Nginx finishes FLV recording
  │
  ▼
exec_record_done → /etc/nginx/vod_process.sh <flv> <streamKey>
  │
  ├─ mkdir -p /var/hls/vod/<streamKey>
  ├─ ffmpeg:
  │    -i <flv>
  │    -c:v libx264 -b:v 2200k -pix_fmt yuv420p
  │    -s 1280x720 -preset superfast -profile:v baseline
  │    -c:a aac -b:a 128k -ar 44100
  │    -g 60 -hls_time 4 -hls_playlist_type vod
  │    -hls_segment_filename /var/hls/vod/<key>/%03d.ts
  │    /var/hls/vod/<key>/index.m3u8
  │
  ├─ curl PATCH http://api:3000/api/streams/by-key/<key>/vod-ready
  │    header X-Internal-Secret
  │    body { vodUrl: "https://<domain>/vod/<key>/index.m3u8" }
  │
  └─ rm -f <flv>
```

Then:

```text
DB stream.vodUrl = https://<domain>/vod/<key>/index.m3u8
  │
  ▼
Caddy /vod/* → root /var/hls/vod + strip /vod
  │
  ▼
Browser HLS.js loads the VOD playlist
```

### 7.3 VOD URL construction

Production media container:

```text
VOD_BASE_URL=https://${DOMAIN}/vod
FINAL_VOD_URL=${VOD_BASE_URL}/${STREAM_KEY}/index.m3u8
```

Caddy:

```caddyfile
handle /vod/* {
    root * /var/hls/vod
    uri strip_prefix /vod
    file_server
}
```

`/vod/<key>/index.m3u8` maps to `/var/hls/vod/<key>/index.m3u8`.

### 7.4 Development VOD is broken

Development `nginx.conf` calls:

```text
exec_record_done bash /etc/nginx/s3_upload.sh $path $name;
```

But `media-server/Dockerfile` copies only:

```text
nginx.conf
vod_process.sh
```

`s3_upload.sh` is **not** in the image, and Compose mounts only `nginx.conf`. So the development recording hook points at a missing file.

Even if it were copied, `s3_upload.sh`:

- writes to `/tmp/vod`, which is not served by the dev Nginx HTTP server;
- tries an S3 upload that is likely unconfigured;
- constructs a fake `https://devcast-vods.s3.amazonaws.com/...` URL.

**Conclusion:** do not expect working VOD in the default development setup. Production uses a different script and a shared host directory.

### 7.5 VOD caveats

- Reusing the same stream key for a second broadcast writes into the same VOD directory and overwrites `index.m3u8` and segments (`ffmpeg -y`).
- `set -e` means an FFmpeg failure stops the script before the API is notified and before the FLV is deleted.
- The API mount `/opt/devcast/data/hls:/var/hls:ro` in the API container is not used by any API route; Caddy serves the files.
- VOD access is unauthenticated. Anyone with the URL can fetch it.
- The raw FLV is deleted after successful processing.

---

## 8. Production routing

```text
https://<domain>/hls/<key>.m3u8
  │
  ▼
Caddy handle /hls/*
  ├─ root * /var/hls/live
  ├─ uri strip_prefix /hls
  └─ file_server
       → /var/hls/live/<key>.m3u8

https://<domain>/vod/<key>/index.m3u8
  │
  ▼
Caddy handle /vod/*
  ├─ root * /var/hls/vod
  ├─ uri strip_prefix /vod
  └─ file_server
       → /var/hls/vod/<key>/index.m3u8
```

The RTMP container does **not** expose `8080` in production. Its HTTP server exists inside the container but is not used by the public.

---

## 9. Failure modes

| Symptom | Where to look | Likely cause |
|---|---|---|
| OBS cannot connect | Nginx logs | Wrong server URL/app name, port blocked |
| OBS connects then disconnects | API logs, Nginx logs | `on_publish` returned 403/409 or could not be reached |
| OBS publishes but no viewer sees live | DB `stream.status`, `/go-live` | Status still SCHEDULED, HLS URL null |
| Playlist 404 | Nginx HLS dir | OBS not publishing, wrong key, `hls_cleanup` removed old segments |
| Playlist loads but segments 404 | Nginx HLS dir | Segments cleaned, path mismatch, Caddy root wrong |
| CORS error | Browser console | Dev Nginx/Caddy headers missing; wrong origin |
| Video plays but no audio | OBS/encoder | Not app code; player starts muted |
| Stream does not end | `/rtmp/done` logs | API unreachable, status not LIVE, instructor already ended |
| VOD URL never appears | `vod_process.sh` log `/var/log/nginx/vod.log` | FFmpeg failed, API secret wrong, volume mismatch |
| VOD 404 | Caddy `/vod` root | `VOD_BASE_URL` or mount path mismatch |
| VOD overwritten | VOD directory | Same stream key reused |

---

## 10. Common confusions

### "Is this WebRTC?"

No. OBS publishes RTMP; Nginx remuxes to HLS; the browser uses HLS.js. HLS is segment-based and adds buffering latency.

### "Does Caddy receive the RTMP stream?"

No. OBS connects directly to port `1935`. Caddy only serves the resulting HLS/VOD files over HTTPS.

### "Does pressing Go Live start the video?"

No. Go Live updates the database and Redis. OBS must separately publish RTMP. Doing one without the other produces a half-working state.

### "Is the HLS URL stored by the server?"

It is stored in `Stream.hlsUrl` when `/go-live` receives it, but the client computes the value. The server does not generate or validate it.

### "Can viewers see the stream key?"

The API hides `streamKey` from non-owners, but the HLS URL is built as `/hls/<streamKey>.m3u8`. Viewers can see that URL in the network panel. Treat the stream key as exposed to anyone who can watch.

### "Are there multiple video qualities?"

No. There is one HLS variant. The quality menu will generally show only source quality.

### "Does the API serve `/hls` in production?"

No. Caddy reads the shared host directory directly. The API's read-only HLS mount is not used by a route.

### "Is VOD available in development?"

Not by default. The dev config calls `s3_upload.sh`, which is not copied into the image.

---

## 11. Key takeaways

1. Video ingestion and application data are separate planes.
2. RTMP auth is stream-key based, not user-session based.
3. Go Live and OBS publish are two independent actions.
4. HLS is single-bitrate with 1 s fragments and a 4 s playlist.
5. Production VOD works through `vod_process.sh` + host disk + Caddy.
6. Development VOD is broken by a missing script.
7. Latency is configured, not measured.
8. HLS URLs reveal the stream key.

---

## 12. Hinglish recap

OBS RTMP se Nginx ko video bhejta hai. Nginx pehle API se stream key check karwata hai, phir video ko 1-second HLS chunks me badal deta hai. Browser HLS.js se wahi chunks fetch karta hai. **Go Live** sirf database status badalta hai; OBS alag se publish karta hai — dono zaroori hain. Production me Caddy `/hls` aur `/vod` files disk se serve karta hai. Recording khatam hone par FFmpeg VOD banata hai aur API ko URL bhejta hai. Development me VOD script image me hi nahi hai, isliye dev VOD expected nahi karna chahiye.

---

## 13. Sources

- [`media-server/nginx.conf`](../../media-server/nginx.conf)
- [`media-server/nginx.prod.conf`](../../media-server/nginx.prod.conf)
- [`media-server/Dockerfile`](../../media-server/Dockerfile)
- [`media-server/vod_process.sh`](../../media-server/vod_process.sh)
- [`media-server/s3_upload.sh`](../../media-server/s3_upload.sh)
- [`Caddyfile`](../../Caddyfile)
- [`docker-compose.yml`](../../docker-compose.yml)
- [`docker-compose.prod.yml`](../../docker-compose.prod.yml)
- [`server/src/routes/streams.ts`](../../server/src/routes/streams.ts)
- [`client/src/components/VideoPlayer.tsx`](../../client/src/components/VideoPlayer.tsx)
- [`client/src/pages/StreamPage.tsx`](../../client/src/pages/StreamPage.tsx)

---

**Previous:** [`05_REQUEST_AND_DATA_FLOW.md`](05_REQUEST_AND_DATA_FLOW.md) · **Next:** [`07_REALTIME_LAYER.md`](07_REALTIME_LAYER.md)
