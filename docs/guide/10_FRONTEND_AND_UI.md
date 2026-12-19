# 10 — Frontend and UI

> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602`
> **Read this after:** [`07_REALTIME_LAYER.md`](07_REALTIME_LAYER.md)
> **Scope:** static code reading only. No browser session, responsive check, or accessibility audit was run.

This file explains how the React app is put together: routes, auth gating, the API client, the stream page, the video player, and which UI controls are real versus decorative.

---

## 1. The app shell

```text
Browser
  │
  ▼
App.tsx
  │
  ├─ getStoredUser() reads localStorage "devcast_user"
  │
  ├─ not logged in
  │    ├─ "/"        → LandingPage
  │    ├─ "/login"   → LoginPage (login mode)
  │    ├─ "/signup"  → LoginPage (register mode)
  │    └─ "*"        → redirect "/"
  │
  └─ logged in
       └─ AppContent
            ├─ Sidebar (fixed left)
            └─ <main>
                 ├─ "/"                 → HomePage (role-specific dashboard)
                 ├─ "/live"             → LiveSessionsPage
                 ├─ "/stream/:streamId" → StreamPage
                 ├─ "/studio"           → CreatorStudioLayout
                 │     ├─ index          → StudioOverview
                 │     ├─ "streams"      → StreamHistory
                 │     └─ "streams/:id"  → StreamDetail
                 ├─ "/challenges"       → ChallengesPage
                 ├─ "/leaderboards"     → LeaderboardsPage
                 ├─ "/settings"         → SettingsPage
                 └─ "*"                 → redirect "/"
```

The app has **one** shell for every logged-in role. There is no separate instructor router and no route-level role guard.

---

## 2. Auth gate and session storage

### 2.1 What "logged in" means

```ts
const user = getStoredUser();   // JSON.parse(localStorage.devcast_user)
const isLoggedIn = !!user;
```

- The check is purely local.
- It does not verify the access token, its expiry, or the user's current role.
- If `devcast_user` is missing or cleared, the app shows the landing page even if a valid token exists.
- If the JSON is malformed, `JSON.parse` throws during render.

### 2.2 What is stored

| Key | Contents | Lifetime |
|---|---|---|
| `devcast_token` | JWT access token | 15 minutes by default |
| `devcast_refresh_token` | Rotating refresh token | 7 days |
| `devcast_user` | `{ id, email, displayName, role }` | until logout/clear |

All three are in `localStorage`, so any XSS can read them. The server's CSP allows `'unsafe-inline'`, `'unsafe-eval'`, and `cdn.jsdelivr.net` (for Monaco), which weakens the usual XSS mitigation.

### 2.3 Registration lets the user choose a role

`LoginPage` sends `role: "VIEWER" | "INSTRUCTOR"` to `/api/auth/register`. There is no approval step and no restriction on who can become an instructor. For a public deployment, that is a product/security decision to revisit.

### 2.4 Logout is local only

```ts
export function logout() {
  localStorage.removeItem('devcast_token');
  localStorage.removeItem('devcast_refresh_token');
  localStorage.removeItem('devcast_user');
}
```

`SettingsPage.handleLogout()` calls this and redirects. It does **not** call `POST /api/auth/logout`, so the refresh token remains valid in Redis until it expires. A copied refresh token can still be used after the user "logs out".

The Axios interceptor does clear storage when a refresh fails, but that is a different path.

---

## 3. API client

`client/src/lib/api.ts` creates one Axios instance:

```text
baseURL = `${VITE_API_URL || ""}/api`
Content-Type: application/json
```

| Environment | `VITE_API_URL` | Effective base |
|---|---|---|
| Vite dev | `http://localhost:3000` (from `.env` / default) | `http://localhost:3000/api` |
| Docker dev | build arg default `http://localhost:3000` | `http://localhost:3000/api` |
| Production | empty string | same-origin `/api` |

### 3.1 Request interceptor

```text
if localStorage.devcast_token exists:
  Authorization: Bearer <token>
```

### 3.2 Response interceptor

```text
on 401 and not already retried:
  refreshToken = localStorage.devcast_refresh_token
  POST /api/auth/refresh { refreshToken }   // raw axios, not the instance
  store new access token
  store rotated refresh token if present
  retry the original request with the new access token

if refresh fails:
  clear all three keys
  window.location.href = "/login"
```

Properties and gaps:

- Only one retry per request (`_retry` flag).
- Concurrent 401s each attempt their own refresh. Because the server rotates and revokes the old refresh token, one of the parallel refreshes can fail and trigger a logout. There is no single-flight refresh queue.
- Network errors are not retried.
- There is no global toast/error boundary; most pages `console.error` and show an empty state.
- Types are hand-written. `MySubmission` exists twice with different shapes (one in `hooks/useStreamState.ts`, one in `lib/api.ts`).
- `listChallengeSessions()` calls `/api/challenges/sessions`, but the server has no such route. It is unused.

### 3.3 API surface used by the UI

| Area | Functions |
|---|---|
| Auth | `register`, `login`, `logout`, `getMyProfile`, `updateProfile`, `updatePassword` |
| Courses | `getMyCourses`, `createCourse` |
| Streams | `listStreams`, `getStream`, `createStream`, `goLive`, `endStream`, `sendChatMessage`, `getStreamEvents`, `uploadThumbnail` |
| Challenges | `listChallenges`, `listAllChallenges`, `createChallenge`, `generateTestCases`, `triggerChallenge`, `endChallenge`, `revealSolution` |
| Submissions | `runCode`, `submitCode`, `getLeaderboard`, `getMySubmissions`, `getGlobalLeaderboard` |
| Studio | `getStudioOverview`, `getStudioStreams`, `getStudioStreamDetail` |

---

## 4. Stream state model

`useStreamState()` is a `useReducer` store for one stream page.

```text
StreamState
  status: "connecting" | "live" | "ended" | "error"
  hlsUrl: string | null
  currentChallenge: ActiveChallenge | null
  mySubmission: MySubmission | null
  viewerCount: number
  lastSeq: number
  serverTimeOffset: number
  chatMessages: ChatMessage[]   // capped at 100
```

### 4.1 Actions

| Action | Effect |
|---|---|
| `SESSION_SNAPSHOT` | Replaces status/HLS/challenge/submission/count; sets `lastSeq` from snapshot and computes `serverTimeOffset` |
| `CHALLENGE_START` | Sets the challenge and clears `mySubmission` |
| `CHALLENGE_END` | Clears challenge and submission |
| `SUBMISSION_RESULT` | Stores run/submit results |
| `HINT_READY` | Adds `aiHint` if the submission ID matches |
| `VIEWER_COUNT_UPDATE` | Updates count |
| `STREAM_END` | Status ended, HLS null, challenge null |
| `SOLUTION_REVEAL` | Adds `solutionCode` to the challenge (never dispatched live; see doc 07) |
| `SET_ERROR` | Status error |
| `CLEAR_SUBMISSION` | Removes submission |
| `CHAT_MESSAGE` | Appends a message, keeps last 100, advances `lastSeq` |
| `EVENT_REPLAY` | Re-appends chat only |
| `RESET_AND_REPLAY` | Rebuilds state for a VOD timestamp |

### 4.2 Server time offset

```text
serverTimeOffset = snapshot.serverTime - Date.now()
remaining = max(0, durationSeconds - floor((Date.now() + offset - startedAt) / 1000))
```

This corrects for clock skew but **not** for network latency, so the timer can be off by roughly the request round-trip. It is a display timer; the server does not enforce it.

---

## 5. StreamPage orchestration

`/stream/:streamId` is the core screen. It is a two-column layout:

```text
┌───────────────────────────────┬──────────────────────────────────────┐
│ LEFT 40% (min 360px)          │ RIGHT 60%                            │
│                               │                                      │
│ ┌───────────────────────────┐ │ ┌──────────────────────────────────┐ │
│ │ VideoPlayer               │ │ │ Instructor: challenge view       │ │
│ │ HLS or VOD                │ │ │ Viewer: ChallengePanel           │ │
│ │ reactions overlay         │ │ │         CodeEditor               │ │
│ └───────────────────────────┘ │ │         ResultsPanel / solution  │ │
│                               │ └──────────────────────────────────┘ │
│ Chat header + viewer count    │                                      │
│ Chat messages                 │                                      │
│ Instructor controls           │                                      │
│ Reaction bar                  │                                      │
│ Chat input                    │                                      │
└───────────────────────────────┴──────────────────────────────────────┘
```

### 5.1 Load sequence

```text
mount
  │
  ├─ getStream(streamId)
  │    ├─ if status ENDED and vodUrl:
  │    │     isVod = true
  │    │     getStreamEvents(streamId)       // first page only
  │    │     dispatch SESSION_SNAPSHOT { status: "ended", hlsUrl: vodUrl }
  │    └─ else if streamKey:
  │          hlsUrlInput =
  │            localhost ? http://localhost:8080/hls/<key>.m3u8
  │                      : <origin>/hls/<key>.m3u8
  │
  ├─ listChallenges(course.id)               // for instructor trigger buttons
  │
  └─ useSocket({ streamId, onEvent })
       └─ snapshot + replay arrive over WS
```

Two sources of truth meet here: REST for stream metadata and challenges, WebSocket for live challenge state. The page does not poll `getStream`; status changes arrive as `stream_end`.

### 5.2 HLS URL construction

The browser computes the playback URL from `streamKey`:

```text
localhost  → http://localhost:8080/hls/<streamKey>.m3u8
otherwise  → <current origin>/hls/<streamKey>.m3u8
```

The API does not generate or validate this URL. `/go-live` simply stores whatever the instructor's page sends.

### 5.3 Run and Submit

```text
Run:
  POST /submissions/run
  → setSubmissionResult({ id: "run-preview", status: "executed", ... })
  → ResultsPanel shows tests

Submit:
  POST /submissions
  → setSubmitCount + 1
  → setSubmissionResult({ id: submissionId, status: "executed", ... })
  → wait for hint_ready over WS
```

Errors from either call are only logged to the console. A viewer can click and see nothing happen if the API rejects the request (rate limit, closed session, sandbox failure).

### 5.4 Instructor controls

Shown only when `isStreamOwner` is true. Ownership is derived from:

```text
isInstructorRole &&
  (streamInfo.isOwner ||
   streamInfo.course.instructor.id === user.id ||
   streamInfo.instructorId === user.id)
```

Controls:

- RTMP server URL `rtmp://<hostname>/live`
- stream key with show/hide + copy
- editable HLS playback URL
- **Go Live**
- **End Stream**
- challenge trigger buttons from the course
- **End Challenge**
- **View Last Leaderboard**
- **+ Create Custom Challenge**

Other instructors viewing the stream are treated as normal viewers.

### 5.5 Starter-code bug when a second challenge starts

```ts
useEffect(() => {
  if (state.currentChallenge?.starterCode && !code) {
    setCode(state.currentChallenge.starterCode);
  }
}, [state.currentChallenge?.starterCode]);
```

`code` is only empty before the first challenge. When the instructor triggers a second challenge, `code` still contains the previous answer, so the new starter code is never loaded. The viewer may unknowingly submit the old challenge's code.

`mySubmission` and `submitCount` are reset, but `code` is not.

### 5.6 ResultsPanel "Analyzing…" for Run

`ResultsPanel` computes:

```text
isWaitingForHint = submission.status !== "ai_evaluated" && !submission.aiHint
```

A **Run** creates a preview with `status: "executed"` and no hint. The panel therefore shows "Analyzing your code..." even though Run never enqueues AI. The same happens after Submit until a hint arrives; if the hint never arrives, the spinner stays.

### 5.7 Reaction duplication

`handleSendReaction` adds a local particle and emits `send_reaction`. The server broadcasts to the whole room, including the sender. The sender therefore renders the particle twice.

---

## 6. VideoPlayer behavior

`VideoPlayer` is used for both live HLS and VOD.

```text
if !hlsUrl:
    placeholder
    ├─ streamEnded → "Stream Has Ended"
    └─ otherwise   → "Connecting..." / "Stream Preview"

if hlsUrl and Hls.isSupported():
    new Hls({ lowLatencyMode, 1s-ish live sync, ... })
    MANIFEST_PARSED → quality list → video.play()
    FRAG_BUFFERED   → mark playing
    ERROR:
      NETWORK → startLoad()
      MEDIA   → recoverMediaError()
      other   → error overlay, destroy

else if native HLS:
    video.src = url
```

### 6.1 The LIVE badge is always shown for VOD

The active-player branch renders a LIVE badge unconditionally:

```tsx
<span className="live-badge"><span className="dot" />LIVE</span>
```

It does not check `isLive` or `streamEnded`. A recorded VOD therefore displays a LIVE badge while playing. Only the no-URL placeholder uses `streamEnded`.

### 6.2 Other player facts

- Starts muted; autoplay may still be blocked, with a click-to-play overlay.
- One HLS variant, so the quality menu usually shows only one level.
- Low-latency settings are configured but not measured.
- HLS URLs are not signed or token-protected.
- The `localhost:8080/hls/` rewrite is a convenience for deployments, not a general URL normalizer.

---

## 7. VOD replay

```text
Ended stream with vodUrl
  │
  ├─ getStreamEvents(streamId)          // default limit 200, no pagination
  ├─ VideoPlayer plays vodUrl
  ├─ every timeupdate → setVideoTime(currentTime)
  └─ useEffect → dispatch RESET_AND_REPLAY {
         events,
         targetTime: videoTime,
         streamStartedAt: stream.startedAt
     }
```

Reducer:

```text
rebuilt = initial state (keep status/hlsUrl)
targetServerTime = streamStartedAt + targetTime * 1000

for each event in order:
  if event.serverTime > targetServerTime: break
  challenge_start → set challenge
  challenge_end / stream_end → clear challenge
  solution_reveal → attach code
  chat_message → append
  update lastSeq

keep last 100 chats
```

Limits:

- Only the **first 200 events** are fetched. The endpoint supports `page` and `limit` up to 1000, but the client never paginates. A long stream loses later challenges, reveals, and chat in replay.
- The reducer assumes the event list is sorted by `serverTime`. The API sorts by `seq`; the two usually agree but are not guaranteed to.
- `mySubmission` is not rebuilt, so past submissions do not reappear in VOD.
- Viewer count and reactions are not replayed.
- Replay recomputes the whole state on every `timeupdate` (several times per second). With ≤200 events this is tolerable, but it is not incremental.
- The chat input and WebSocket remain active on an ended stream. A VOD viewer can still POST a chat message because the chat route does not check stream status.
- ChallengePanel receives `virtualNow` so its timer follows the video position, not wall-clock time.

---

## 8. Other pages

### 8.1 Landing page (`/`, logged out)

- Marketing layout with hero, features, workflow, and CTA.
- Hardcoded social proof: `12 LIVE`, `8,420+ developers online`, `1,284 watching now`.
- `StreamSimulator` runs fake chat/viewer/leaderboard timers.
- None of these numbers come from the API.

### 8.2 Home dashboards (`/`, logged in)

`HomePage` chooses by stored role:

```text
INSTRUCTOR → InstructorDashboard
VIEWER     → ViewerDashboard
```

Both fetch once on mount; neither subscribes to live updates. Statistics and achievements are derived from existing REST data.

### 8.3 Live Sessions (`/live`)

- `listStreams()` once on mount.
- Client-side category filters (All / Live / Upcoming / Past), search, and sorting.
- No polling or WebSocket. A newly started stream appears only after a reload.
- Instructors get a "create stream" modal.

### 8.4 Challenges (`/challenges`)

- Loads all challenges, the user's submissions, and live streams in parallel, once.
- Derives per-challenge best score, last attempt, and completion status.
- "Live now" comes from `ACTIVE` challenge sessions on `LIVE` streams in Postgres.
- Difficulty is **derived from the number of test cases** (`difficultyFromTests`), not from a real difficulty field.
- No refresh after the initial load.

### 8.5 Leaderboards (`/leaderboards`)

- Global tab: `GET /api/leaderboard/global` + `/submissions/my`.
- Session tab: lists streams, then a selected session leaderboard.
- Achievements are derived **client-side** from the submission summary (`lib/achievements.tsx`): first submission, perfect score, five attempts, two languages, sub-100 ms, etc.
- The session `Leaderboard` component polls every 5 seconds; while the challenge is active the API returns an empty list with `status: "in_progress"`.

### 8.6 Settings (`/settings`)

Real:

- Profile display name and email update.
- Password change (`currentPassword`, `newPassword`).
- Logout (local only).

Not wired:

- Theme selector is a static label ("Use sidebar toggle").
- Code editor font size `<select>` has no `value` or `onChange`.
- Default language `<select>` has no handler.
- Notification toggles are visual only; the custom switch does not move when clicked because its position is computed from the initial `default` value, not state.

Password mismatch:

```text
client check:  newPassword.length < 6  → "at least 6 characters"
server schema: min(8)
```

A 6–7 character password passes the client check and is rejected by the server with a generic error.

### 8.7 Studio (`/studio`)

- Instructor-oriented analytics pages: overview, stream history, stream detail.
- The route is not role-guarded, but the API mutations are instructor-only.
- Uses REST only; no live socket updates.

---

## 9. Visual and UX limitations

| Area | Limitation |
|---|---|
| Layout | Fixed 40/60 split with `minWidth: 360`; no mobile breakpoint in StreamPage |
| Styling | Mostly inline styles plus CSS variables; limited focus-visible styling |
| Errors | Most failures are `console.error`; users often see nothing |
| Loading | Some skeletons on dashboards; stream page has no skeleton |
| Polling | Only the session leaderboard polls (5 s) |
| Live freshness | Stream lists and dashboards do not auto-refresh |
| Empty states | Present on several pages (challenges, leaderboards, live sessions) |
| Chat | No moderation, rate limit, or message deletion |
| Reactions | Sender sees a duplicate; REST fallback is broken |
| Solution reveal | Not shown live due to the missing socket listener |
| VOD | LIVE badge shown; only first 200 events; no submission state |
| Achievements | Derived on the client; no server record |
| Settings | Preferences and notifications are placeholders |
| Auth UX | Role/expiry trusted from localStorage; no route guard for studio |

---

## 10. Failure modes

| Symptom | Likely cause | Evidence |
|---|---|---|
| App shows landing page despite a token | `devcast_user` missing/invalid | `getStoredUser()` |
| Sudden logout after parallel API calls | Refresh token rotation race | Response interceptor |
| Clicking Run shows nothing | API error only logged | `handleRun` catch |
| "Analyzing your code..." after Run | `status !== "ai_evaluated"` | `ResultsPanel` |
| New challenge keeps old code | Starter code only set when `code` is empty | `StreamPage` effect |
| Revealed solution not visible | `solution_reveal` not in socket listener list | `useSocket` |
| VOD shows LIVE | Active player always renders LIVE badge | `VideoPlayer` |
| VOD misses late challenges | Only first 200 events fetched | `getStreamEvents` |
| Settings toggles do nothing | No state/handlers | `SettingsPage` |
| 6-character password fails | Client min 6, server min 8 | `SettingsPage` + `auth.ts` |
| Studio accessible to viewers | No route role guard | `App.tsx` |
| Chat still allowed on ended stream | Chat route has no status check | `streams.ts` |

---

## 11. Common confusions

### "Is there a separate instructor app?"

No. One app, one shell, role-specific dashboards, and owner-only controls on the stream page.

### "Does the client enforce permissions?"

Only for hiding UI. The server enforces instructor/owner rules on mutations. The client's stored role and owner checks are convenience.

### "Is the route guard secure?"

It is not a security boundary. It only decides which screens to render based on `localStorage`. API authorization is the real control.

### "Does the timer stop submissions?"

The timer disables the buttons in the browser. The server accepts submissions until the challenge session is closed.

### "Is the HLS URL from the server?"

The server stores the string it receives, but the client builds it from the stream key.

### "Does VOD use a different player?"

No, the same `VideoPlayer` with a VOD URL. It still shows the LIVE badge.

### "Are achievements stored?"

No. They are computed from `/submissions/my` on the client.

### "Is chat real-time via WebSocket?"

Sending is REST (`POST /streams/:id/chat`); receiving is WebSocket. There is no client-side WebSocket chat emit.

### "Does the app refresh live stream lists automatically?"

No. Only the per-session leaderboard polls.

---

## 12. Key takeaways

1. `App.tsx` gates the whole app on a `localStorage` user object, not on a verified token.
2. The API client adds the JWT and refreshes once on 401; parallel refreshes can race.
3. `useStreamState` is the single reducer for snapshot, challenge, chat, submission, and viewer count.
4. StreamPage combines REST metadata with WebSocket live state and builds the HLS URL itself.
5. Starter code is not replaced when a second challenge starts.
6. Run shows a permanent "Analyzing…" hint panel because no AI job is enqueued.
7. The player always shows LIVE, including for VOD.
8. VOD replay is built from the first 200 persisted events and does not restore submissions.
9. Settings preferences and notifications are not wired; password rules differ from the server.
10. Several dashboards fetch once and never refresh.

---

## 13. Hinglish recap

Frontend React + Vite ka SPA hai. Login ke baad `App.tsx` localStorage ke `devcast_user` ke basis par poora shell dikhata hai; routes me dashboard, live sessions, stream, studio, challenges, leaderboards aur settings hain. API client har request me JWT lagata hai aur 401 par ek baar refresh karta hai. Stream page REST se stream info leta hai aur WebSocket se live challenge/chat/viewer count; HLS URL browser khud stream key se banata hai. Do saaf bugs hain: doosra challenge aane par starter code purana hi rehta hai, aur **Run** ke baad ResultsPanel hamesha "Analyzing..." dikhata hai. VOD wahi player use karta hai isliye LIVE badge dikhta hai, aur replay sirf pehle 200 events se banta hai. Settings ke preferences/notifications zyadatar dummy hain, aur password client me 6 characters maangta hai jabki server 8 maangta hai.

---

## 14. Sources

- [`client/src/App.tsx`](../../client/src/App.tsx)
- [`client/src/lib/api.ts`](../../client/src/lib/api.ts)
- [`client/src/pages/LoginPage.tsx`](../../client/src/pages/LoginPage.tsx)
- [`client/src/pages/LandingPage.tsx`](../../client/src/pages/LandingPage.tsx)
- [`client/src/pages/HomePage.tsx`](../../client/src/pages/HomePage.tsx)
- [`client/src/pages/LiveSessionsPage.tsx`](../../client/src/pages/LiveSessionsPage.tsx)
- [`client/src/pages/ChallengesPage.tsx`](../../client/src/pages/ChallengesPage.tsx)
- [`client/src/pages/LeaderboardsPage.tsx`](../../client/src/pages/LeaderboardsPage.tsx)
- [`client/src/pages/SettingsPage.tsx`](../../client/src/pages/SettingsPage.tsx)
- [`client/src/pages/StreamPage.tsx`](../../client/src/pages/StreamPage.tsx)
- [`client/src/hooks/useSocket.ts`](../../client/src/hooks/useSocket.ts)
- [`client/src/hooks/useStreamState.ts`](../../client/src/hooks/useStreamState.ts)
- [`client/src/components/VideoPlayer.tsx`](../../client/src/components/VideoPlayer.tsx)
- [`client/src/components/ChallengePanel.tsx`](../../client/src/components/ChallengePanel.tsx)
- [`client/src/components/ResultsPanel.tsx`](../../client/src/components/ResultsPanel.tsx)
- [`client/src/components/CodeEditor.tsx`](../../client/src/components/CodeEditor.tsx)
- [`client/src/components/Leaderboard.tsx`](../../client/src/components/Leaderboard.tsx)
- [`client/src/lib/achievements.tsx`](../../client/src/lib/achievements.tsx)
- [`client/src/lib/difficulty.ts`](../../client/src/lib/difficulty.ts)
- [`server/src/routes/auth.ts`](../../server/src/routes/auth.ts)

---

**Previous:** [`09_AI_AND_ASYNC_JOBS.md`](09_AI_AND_ASYNC_JOBS.md) · **Next:** [`11_DATA_MODEL_AND_STORAGE.md`](11_DATA_MODEL_AND_STORAGE.md)
