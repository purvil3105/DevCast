# 08 — Code Execution Sandbox

> **Inspected commit:** `bcd007240fe3c01daf7d64fd30df6afae9174602`
> **Read this after:** [`07_REALTIME_LAYER.md`](07_REALTIME_LAYER.md)
> **Scope:** static code reading only. No code was executed, no container was started, and no escape test was attempted.

This file follows one click on **Run** or **Submit** from the browser to a short-lived Docker container, and explains what the sandbox does and does not protect.

---

## 1. The execution path in one diagram

```text
┌──────────────────┐
│ Browser          │
│ Monaco editor    │
│ Run / Submit     │
└────────┬─────────┘
         │ POST /api/submissions/run
         │ POST /api/submissions
         ▼
┌──────────────────────────────────────────────┐
│ API server (:3000)                           │
│                                              │
│ 1. authenticate + rate limit                 │
│ 2. challenge session must be ACTIVE          │
│ 3. API preflight (regex, small list)         │
│ 4. fetch POST sandbox:4000/execute           │
│    abort after SANDBOX_TIMEOUT_MS + 2000     │
└────────┬─────────────────────────────────────┘
         │ HTTP, internal Docker network
         ▼
┌──────────────────────────────────────────────┐
│ Sandbox service (:4000)                      │
│                                              │
│ 1. sandbox preflight (larger regex list)     │
│ 2. write code to /tmp/devcast-sandbox-xxxx   │
│ 3. invoke `docker` CLI for each test         │
│ 4. collect stdout, compare, clean up         │
└────────┬─────────────────────────────────────┘
         │ /var/run/docker.sock
         ▼
┌──────────────────────────────────────────────┐
│ Host Docker daemon                           │
│                                              │
│ sibling containers:                          │
│   gcc:13          (C++ compile/run)          │
│   python:3.11-alpine                         │
│   node:20-alpine                             │
│                                              │
│ each run: --network none, memory cap,        │
│           CPU cap, bind mount, timeout       │
└──────────────────────────────────────────────┘
```

**Key idea:** the sandbox service is not itself the security boundary. It asks the host Docker daemon to start *sibling* containers. That gives real process isolation, but it also gives the sandbox container control over the host's Docker socket, which is a very powerful capability.

---

## 2. Who calls what

| Step | Component | Code |
|---|---|---|
| Trigger | Browser | `runCode()` / `submitCode()` in `client/src/lib/api.ts` |
| Validation | API | `server/src/routes/submissions.ts` |
| API preflight | API | `preflightCheck()` in `server/src/services/sandbox.ts` |
| HTTP call | API | `executeSandbox()` → `POST ${SANDBOX_URL}/execute` |
| Sandbox preflight | Sandbox | `preflight.ts` |
| Execution | Sandbox | `runner.ts` → `docker run …` |
| Grading | API | compare `passed` / `total`, upsert `Submission` |
| Async feedback | API worker | BullMQ → Gemini (see [`09_AI_AND_ASYNC_JOBS.md`](09_AI_AND_ASYNC_JOBS.md)) |

There are **two different preflight implementations**. They are not identical, and the API's version is weaker.

---

## 3. API-side validation and limits

### 3.1 Request shape

`POST /api/submissions/run` and `POST /api/submissions` both require:

```json
{
  "code": "…",
  "language": "cpp | python | javascript",
  "challengeSessionId": "uuid"
}
```

Missing any field → `400`.

### 3.2 Checks before execution

```text
authenticate JWT
        │
        ├─ /run     → 20 requests / 5 min per user + session
        └─ /submit  → 5 requests / 5 min per user + session
        │
        ▼
SELECT challenge_session + challenge
        │
        ├─ not found        → 404
        ├─ status !== ACTIVE → 400 ("submissions are closed")
        └─ ok
        │
        ▼
timeLimitMs   = config.time_limit_ms   || 5000
memoryLimitMb = config.memory_limit_mb || 128
```

Important: the `language` sent by the client is trusted. The server does not compare it with the challenge's `language`. A viewer can send `javascript` for a Python challenge.

### 3.3 API preflight

`server/src/services/sandbox.ts` rejects:

| Language | Patterns |
|---|---|
| JavaScript | `require('fs')`, `require('child_process')`, `process.exit/env/binding`, `require('net')`, `require('http')`, `require('https')` |
| Python | `import os`, `import subprocess`, `__import__`, `import socket` |
| C++ | no patterns |

If a pattern matches, the API returns a result with every test marked failed and `executionTimeMs: 0`. It does **not** throw, so a submission can still be saved as `EXECUTED` with `0/N` passed.

This list is easy to bypass (string concatenation, aliasing, `globalThis`, etc.). Its own comment says it is "NOT a security guarantee."

### 3.4 API timeout

```text
AbortController
timeout = SANDBOX_TIMEOUT_MS + 2000     // default 10s + 2s = 12s
```

On abort, the API returns all tests failed with `"Execution timed out"`.

The timeout is **not** a cancellation. The HTTP request is aborted, but the sandbox process and its Docker containers keep running. A long compile plus several tests can easily exceed 12 seconds even when each individual step is within its own limit.

---

## 4. Sandbox preflight

`sandbox/src/preflight.ts` is stricter but still regex-only:

| Language | Additional patterns beyond the API list |
|---|---|
| JavaScript | `dgram`, `cluster`, `worker_threads`, `eval(`, `Function(` |
| Python | `shutil`, `exec(`, `eval(` |
| C++ | `stdlib.h`, `cstdlib`, `sys/types.h`, `sys/socket.h`, `unistd.h`, `system(`, `popen(`, `exec(`, `fork(` |

It also rejects code longer than **50 KB**.

### The JavaScript conflict

The AI starter templates and templates in `ai-worker.ts` begin with:

```js
const fs = require('fs');
```

The API preflight rejects `require('fs')` **before** the sandbox is even called. So the generated Node.js competitive-programming starters cannot run. This is a verified inconsistency between the template generator and the preflight.

The sandbox preflight would also reject `readFileSync`, but only if the API preflight did not already stop it.

### Regex bypasses

Preflight is a speed bump, not a boundary. It cannot understand:

- dynamically constructed module names;
- indirect calls;
- code hidden in strings and evaluated by a permitted API;
- resource exhaustion within the allowed limits.

The actual isolation comes from the container flags.

---

## 5. How code is executed

### 5.1 Temporary directory

```text
tmpDir = fs.mkdtempSync(os.tmpdir() + "/devcast-sandbox-")
mountDir = tmpDir with backslashes replaced by "/"
```

The sandbox writes the user's code into this directory and bind-mounts it into the execution container at `/app`.

### 5.2 Language branches

| Language | Preparation | Image | Execution |
|---|---|---|---|
| `cpp` | write `solution.cpp`; compile once with `g++ -O2` | `gcc:13` | run `/app/solution <input>` with stdin |
| `python` | write `solution.py` | `python:3.11-alpine` | CP style: run file with stdin; function style: generated `runner.py` imports and calls it |
| `javascript` | write `solution.js` | `node:20-alpine` | CP style: run file with stdin; function style: generated `runner.js` requires and calls it |
| anything else | no file written | — | loop produces empty output; tests fail |

There is **no TypeScript branch**. The seed database contains two `typescript` challenges ("Typed Array Flatten", "Debounce with Generics"), but the runner cannot execute TypeScript. Selecting them will not work as intended.

### 5.3 C++ specifics

```text
compile:
  docker run --rm --network none --memory 512m --cpus 1
    -v <tmpDir>:/app:rw
    gcc:13 g++ -O2 /app/solution.cpp -o /app/solution
  timeout: 15s

run (per test):
  docker run -i --rm --network none --memory 128m --cpus 1
    -e INPUT=<input>
    -v <tmpDir>:/app:ro
    gcc:13 /app/solution <input>
  stdin: test input
  timeout: min(max(timeLimitMs, 4000), 10000)
```

C++ input is provided **twice**: through stdin and as `argv[1]` (and as the `INPUT` environment variable). The starter templates read from `cin`, so both paths work for typical solutions.

### 5.4 Python specifics

CP-style detection:

```text
code contains "input(" OR "sys.stdin"
```

- CP style: run `solution.py` directly with the test input on stdin.
- Function style: generate `runner.py` that imports `/app/solution.py`, picks the **first callable attribute in alphabetical order** that does not start with `__`, parses the input as `[args]`, calls it, and prints JSON `{result, stdout, error?}`.

Picking the first callable is fragile: imported functions or helper names can be selected before the intended `solve` or `two_sum`. The generated templates use names like `two_sum`, `is_palindrome`, `max_subarray`, `solve`, so in simple cases it works.

### 5.5 JavaScript specifics

CP-style detection:

```text
code contains "readline" OR "readFileSync(0)"
```

- CP style: run `solution.js` directly with stdin.
- Function style: generate `runner.js` that `require`s `/app/solution.js`, takes `module.exports` (or `.default`), parses the input as `[args]`, calls it, and prints JSON. Promises are handled.

The wrapper requires an exported **function**. A class export (for example the seeded `LRUCache`) is `typeof "function"` but calling it without `new` throws. The seed's LRU challenge is therefore not runnable through the function-style runner without a different harness.

### 5.6 Container flags

There are two flag sets in `runner.ts`:

```text
baseDockerArgs (function-style Python/JS):
  --rm
  --network none
  --memory 256m
  --cpus 1
  --read-only
  --cap-drop=ALL
  --security-opt=no-new-privileges

CP-style branches (C++, Python CP, JS CP):
  -i
  --rm
  --network none
  --memory 128m
  --cpus 1
  -v <tmpDir>:/app:ro
```

The CP-style branches **omit** `--read-only`, `--cap-drop=ALL`, and `--security-opt=no-new-privileges`. They still have no network and a memory/CPU cap, but they are less hardened than the function-style path.

### 5.7 What is ignored

| Setting | Reality |
|---|---|
| `memoryLimitMb` request field | Ignored. Memory is hardcoded to `128m` (run) or `512m` (C++ compile). |
| `timeLimitMs` | Only used as a timeout clamp: `min(max(value, 4000), 10000)`. Values below 4s become 4s. |
| Number of tests | No cap in the runner. Each test starts a new container. |
| Disk usage | No quota or `--storage-opt`. |
| Processes | No `--pids-limit`. |
| Wall-clock total | No overall budget in the sandbox. |

---

## 6. Output comparison and grading

```text
raw stdout
   │
   ├─ try JSON.parse
   │    ├─ object with "result" or "error" → wrapper result
   │    └─ other JSON                     → { result: parsed }
   └─ parse failed → { result: raw string, stdout: raw string }
   │
   ▼
expected = JSON.parse(expected_output) if possible, else raw string
   │
   ▼
actualStr   = JSON.stringify(result) if object, else String(result).trim()
expectedStr = JSON.stringify(expected) if object, else String(expected).trim()
looseMatch  = remove ALL whitespace from both and compare
passed      = exact match OR loose match OR raw string match
```

Consequences:

- Whitespace is ignored, so `"1 2"` and `"12"` are considered equal. For problems where spacing is significant, this can mark a wrong answer as correct.
- Object comparison uses `JSON.stringify`, so key order matters.
- A raw stdout comparison is also accepted.
- On compile error, every test is failed with a `Compilation Error` message.
- On timeout, the error becomes `"Execution timed out"`.

Grading in `submissions.ts` is simple:

```text
score = round((passed / total) * 100)
```

There is no partial credit beyond test count, no hidden test set, and no plagiarism check.

---

## 7. Run vs Submit

| | `POST /submissions/run` | `POST /submissions` |
|---|---|---|
| Saves a row | no | yes, upsert by `(challengeSessionId, userId)` |
| AI evaluation | no | yes, enqueued after the response |
| Response | `200 { testResults, executionTimeMs, saved: false }` | `202 { submissionId, testResults, executionTimeMs, status: "evaluating" }` |
| Rate limit | 20 / 5 min | 5 / 5 min |
| Requires active session | yes | yes |

`Run` is a preview. `Submit` replaces the previous submission for the same user and session, resets `aiHint` and `aiScore`, and enqueues a new AI job.

The browser does not enforce the rate limits; it only disables buttons while a request is in flight.

---

## 8. Development vs production wiring

### 8.1 Development

```text
sandbox container:
  ports: 4000:4000
  volumes:
    - /var/run/docker.sock:/var/run/docker.sock
  environment:
    - PORT=4000
```

Missing: a host-backed `/tmp` mount.

### 8.2 Production

```text
sandbox container:
  volumes:
    - /var/run/docker.sock:/var/run/docker.sock
    - /opt/devcast/data/sandbox-tmp:/tmp
  security_opt:
    - no-new-privileges:true
  networks: internal
```

Production maps the sandbox container's `/tmp` to a host directory. That matters because the `docker` CLI asks the **host** daemon to bind-mount `<tmpDir>`. The host must be able to see the same path the sandbox wrote.

### 8.3 Why development execution is likely broken

```text
sandbox writes /tmp/devcast-sandbox-abc/solution.py
        │
        │ this is inside the sandbox container's writable layer
        ▼
docker CLI asks host daemon:
  -v /tmp/devcast-sandbox-abc:/app:ro
        │
        ▼
host has no such directory (or Docker creates an empty one)
        │
        ▼
container sees an empty /app → "No such file or directory"
```

Without the `/tmp` bind mount, the host path and the sandbox path are different. This guide did not run the stack, so treat this as a strong static inference rather than an observed failure. The production Compose file explicitly fixes the mismatch; the development file does not.

### 8.4 Sandbox exposure

- Development publishes port `4000` on the host. `POST /execute` has **no authentication**. Anyone who can reach port 4000 can ask the sandbox to run code.
- Production does not publish `4000`; only the internal Docker network can reach it. That is better, but it still trusts every container on that network.

---

## 9. Security analysis

### 9.1 What the design gets right

- Code runs in a separate container, not in the API process.
- `--network none` blocks outbound network access from user code.
- Memory and CPU are capped.
- A per-run timeout exists.
- Containers are removed with `--rm`.
- Function-style Python/JS runs use `--read-only`, `--cap-drop=ALL`, and `no-new-privileges`.
- The temporary directory is deleted in a `finally` block.

### 9.2 What is weak or missing

| Risk | Detail |
|---|---|
| Docker socket = host root | The sandbox container can control the host Docker daemon. A compromise of the sandbox service is effectively a host compromise. |
| No microVM | This is container isolation, not Firecracker/gVisor/Kata. |
| No user namespace | Containers run as root inside their namespaces by default. |
| No seccomp/AppArmor profile | Only Docker defaults apply. |
| CP branches are less hardened | No `--read-only`, `--cap-drop`, or `no-new-privileges`. |
| No PID limit | Fork bombs are limited mainly by memory/CPU and timeout. |
| Fixed memory limit | Challenge config cannot raise or lower it. |
| No disk quota | A process can write inside its writable layer until the host fills. |
| No output cap beyond `maxBuffer` | `maxBuffer` is 50 KB for runs and 100 KB for compiles. |
| API abort does not stop containers | Work continues after the caller times out. |
| No authentication on `/execute` | Anyone with network access to the sandbox in development can run code. |
| Regex preflight | Trivially bypassable; should not be counted as a security control. |
| Secrets in environment | The sandbox container has no app secrets, which is good; but the Docker socket is more valuable than most secrets. |

### 9.3 What was not tested

- Container escape attempts.
- Fork bombs, disk filling, or CPU exhaustion.
- Whether `--network none` is sufficient for all images.
- Whether the host `docker` CLI is available and permitted in every deployment.
- Image pull behavior on a cold host.

---

## 10. Failure modes

| Symptom | Likely cause | Where to look |
|---|---|---|
| All tests fail with "disallowed patterns" | API preflight regex matched | API logs, `services/sandbox.ts` |
| All tests fail with "No such file or directory" | Host cannot see the temp directory | Sandbox `/tmp` mount, Docker daemon |
| C++ compile error about missing file | Same path mismatch | Compile stderr |
| `docker: command not found` | Image built without `docker-cli` | Sandbox Dockerfile |
| `permission denied` on Docker socket | Socket not mounted or wrong permissions | Compose volumes |
| API returns timeout but containers keep running | 12s API abort, longer sandbox work | API and Docker logs |
| TypeScript challenge never runs | No TypeScript branch | `runner.ts` |
| JS starter rejected immediately | `require('fs')` in template | AI template + API preflight |
| Submission saved with 0/N and `EXECUTED` | Preflight returns failures without throwing | `submissions.ts` |
| Different results in dev vs prod | `/tmp` parity and image availability | Compose files |

---

## 11. Common confusions

### "Is the sandbox a microVM?"

No. It starts ordinary Docker containers. The README/system design may mention Firecracker as a future option; the code does not use it.

### "Does the API run the code?"

No. The API validates and forwards to the sandbox over HTTP. The sandbox runs the Docker CLI.

### "Is `memoryLimitMb` enforced?"

No. It is accepted in the request but ignored; the runner hardcodes memory limits.

### "Does the preflight make it safe?"

No. It is a regex filter with known bypasses. The container flags are the real boundary.

### "Can user code access the internet?"

No, execution containers use `--network none`.

### "Can user code read the challenge's hidden tests?"

There are no hidden tests. Every test case, including expected output, is sent to the browser and stored in Postgres. The AI also receives failing-case expected values.

### "Can a viewer change the language?"

Yes. The client sends the language and the server trusts it; it is not checked against the challenge.

### "Does the sandbox support every seeded challenge?"

No. Two seeded challenges use `typescript`, which the runner does not implement. The LRU JavaScript challenge exports a class, while the function-style runner expects a callable function.

### "Does `Run` save my code?"

No. Only `Submit` upserts a submission.

---

## 12. Key takeaways

1. API and sandbox are separate services; the sandbox uses the host Docker socket to start sibling containers.
2. Isolation is container-based, not a microVM, and the socket makes the sandbox host-critical.
3. Two preflights exist; the API's is weaker, and both are regex-only.
4. Languages are `cpp`, `python`, and `javascript` only. TypeScript challenges in the seed cannot run.
5. Memory limits are hardcoded; `timeLimitMs` is clamped to 4–10 seconds per test.
6. The API aborts at ~12 seconds but does not stop sandbox work.
7. Development likely fails on path parity because `/tmp` is not host-backed; production mounts it explicitly.
8. Expected outputs are not secret: they go to the viewer and to the AI.
9. Grading is pass-count based, with whitespace-insensitive comparison.
10. No security or load testing was performed for this guide.

---

## 13. Hinglish recap

Browser se **Run/Submit** aata hai, API pehle JWT, rate limit aur challenge active check karta hai, phir apna chhota regex preflight chalata hai. Uske baad request sandbox service `:4000` par jaati hai, jo asli preflight karke code ko `/tmp` me likhta hai aur host ke Docker socket se sibling container start karta hai — C++ ke liye `gcc:13`, Python ke liye `python:3.11-alpine`, JS ke liye `node:20-alpine`. Container me network band, memory/CPU limit aur timeout hota hai. Output ko expected se compare karke pass count nikala jata hai. Do bade issues: TypeScript support hi nahi hai, aur dev me `/tmp` host se shared nahi hai isliye container ko code file milne me dikkat aa sakti hai. Preflight security guarantee nahi hai; asli boundary Docker flags hain, aur Docker socket ka access bahut powerful hai.

---

## 14. Sources

- [`server/src/routes/submissions.ts`](../../server/src/routes/submissions.ts)
- [`server/src/services/sandbox.ts`](../../server/src/services/sandbox.ts)
- [`sandbox/src/index.ts`](../../sandbox/src/index.ts)
- [`sandbox/src/preflight.ts`](../../sandbox/src/preflight.ts)
- [`sandbox/src/runner.ts`](../../sandbox/src/runner.ts)
- [`sandbox/Dockerfile`](../../sandbox/Dockerfile)
- [`docker-compose.yml`](../../docker-compose.yml)
- [`docker-compose.prod.yml`](../../docker-compose.prod.yml)
- [`server/prisma/seed.ts`](../../server/prisma/seed.ts)
- [`client/src/pages/StreamPage.tsx`](../../client/src/pages/StreamPage.tsx)

---

**Previous:** [`07_REALTIME_LAYER.md`](07_REALTIME_LAYER.md) · **Next:** [`09_AI_AND_ASYNC_JOBS.md`](09_AI_AND_ASYNC_JOBS.md)
