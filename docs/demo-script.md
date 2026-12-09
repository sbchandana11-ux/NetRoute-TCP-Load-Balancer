# NetRoute — 5-Minute College Presentation

This is a practical, rehearsed sequence. It assumes the project has already been built
and that the three demo backends are running. Do **not** run `scripts\build.bat` during
the presentation; it takes too long and is not part of the demo.

## Before the presentation (10 minutes earlier)

```bat
cd /d "C:\path\to\CN project"

scripts\stop-netroute.bat
scripts\stop-backends.bat

scripts\start-backends.bat
scripts\start-netroute.bat
```

Then:

1. Open <http://localhost:8080> in a browser at 100% zoom, wide enough to show the KPI
   cards and backend cards without scrolling.
2. Open a second terminal in the project folder for the commands below.
3. Run `scripts\status.bat` once and leave the output visible.
4. Confirm the dashboard shows **3/3 HEALTHY** and the algorithm is **Adaptive**.

Keep `scripts\demo-failover.bat` ready in a third terminal if possible, because it
takes 20–30 seconds and you can talk while it runs.

## Timeline

| Time | Action | Command / click | What to say |
|---|---|---|---|
| 0:00–0:25 | Introduce the project | — | “NetRoute is a Layer-4 TCP load balancer in Java 21. Clients connect to port 7000; NetRoute chooses a healthy backend and relays bytes in both directions. Spring Boot on 8080 is only the dashboard and API.” |
| 0:25–0:50 | Show the running system | `scripts\status.bat` | “Three backends are healthy, the proxy is on 7000, and every number here comes from real sockets.” |
| 0:50–1:30 | Round Robin | Switch algorithm, then 9 connections | “Round Robin is deterministic: A, B, C, A, B, C… With 9 connections we expect 3 per backend.” |
| 1:30–2:15 | Least Connections | Hold 3 connections, then 3 more | “Least Connections uses the active count. The first three go to A, B, C; the next three also spread because each backend now has one active connection.” |
| 2:15–3:15 | Failure and recovery | `scripts\demo-failover.bat` | “Backend-B is killed for real. After three failed health checks it becomes UNHEALTHY and leaves the pool. The backend-failure counter increments. After restart it must pass two checks before it returns.” |
| 3:15–3:50 | Load test | `scripts\test-load.bat --clients 20 --connections 120 --messages 3` | “120 connections across 20 client threads, 360 request/response pairs, zero failures. The dashboard totals and per-backend distribution update live.” |
| 3:50–4:30 | Adaptive | Switch to Adaptive; optional 30-connection run | “Adaptive scores each backend by active connections, measured latency and weight. The lowest score wins, so a slow backend is avoided.” |
| 4:30–5:00 | Conclusion | — | “The project demonstrates real TCP forwarding, three algorithms, health monitoring, automatic failover and recovery, bounded concurrency, honest metrics and graceful shutdown. Limitations are Layer-4 only, TCP-level health and in-memory state.” |

## Exact commands

### 1. Round Robin — 9 connections

```powershell
Invoke-RestMethod -Method Put -Uri http://localhost:8080/api/algorithm `
  -ContentType "application/json" -Body '{"algorithm":"ROUND_ROBIN"}'

scripts\test-load.bat --clients 1 --connections 9 --messages 1
```

Expected distribution: **Backend-A 3, Backend-B 3, Backend-C 3**.

If you prefer to show the cycle in the dashboard event log, open 9 connections one at a
time instead of using the load client.

### 2. Least Connections — persistent connections

Paste this block into PowerShell. It opens three connections and keeps them open:

```powershell
function Open-Held {
    $c = New-Object System.Net.Sockets.TcpClient('127.0.0.1', 7000)
    $s = $c.GetStream()
    $w = New-Object System.IO.StreamWriter($s, [System.Text.Encoding]::ASCII)
    $w.NewLine = "`n"; $w.AutoFlush = $true
    $r = New-Object System.IO.StreamReader($s, [System.Text.Encoding]::ASCII)
    $w.WriteLine('INFO'); $line = $r.ReadLine()
    $name = if ($line -match 'name=([^ ]+)') { $Matches[1] } else { 'ERR' }
    [pscustomobject]@{ Client = $c; Name = $name }
}

Invoke-RestMethod -Method Put -Uri http://localhost:8080/api/algorithm `
  -ContentType "application/json" -Body '{"algorithm":"LEAST_CONNECTIONS"}'

$held = @(1..3 | ForEach-Object { Open-Held })
$held.Name
Invoke-RestMethod http://localhost:8080/api/backends |
  Select-Object name, activeConnections
```

Expected: the three names are **A, B, C** (in some order), and each backend has
**activeConnections = 1**.

Open three more while the first three are still held:

```powershell
$more = @(1..3 | ForEach-Object { Open-Held })
$more.Name
Invoke-RestMethod http://localhost:8080/api/backends |
  Select-Object name, activeConnections
```

Expected: each backend now has **2 active connections**, because Least Connections
always chooses the current minimum and rotates ties.

Close them all:

```powershell
($held + $more) | ForEach-Object { $_.Client.Close() }
Start-Sleep -Seconds 1
Invoke-RestMethod http://localhost:8080/api/backends |
  Select-Object name, activeConnections
```

Expected: **0 active** on all three.

### 3. Failure and recovery

Switch to Round Robin first so the post-recovery distribution is deterministic. The
failover mechanism itself is algorithm-independent.

```powershell
Invoke-RestMethod -Method Put -Uri http://localhost:8080/api/algorithm `
  -ContentType "application/json" -Body '{"algorithm":"ROUND_ROBIN"}'

scripts\demo-failover.bat
```

Expected output (abridged):

```
Stopping Backend-B (PID ...) to simulate a crash...
Detected: Backend-B is UNHEALTHY after 3 consecutive failed checks.

Opening 9 TCP connections while Backend-B is down:
  ...
PASS: no traffic was routed to the unhealthy backend.

Restarting Backend-B...
Recovered: Backend-B is HEALTHY; the recovery threshold was reached automatically.

Opening 9 TCP connections after recovery:
  ...
PASS: recovered backend is serving traffic again.

Failover and automatic recovery demonstrated successfully.
```

While it runs, point at the dashboard:

- **Backend failures** KPI increments by 1.
- **Connection failovers** stays 0 for this test, because no client attempted the
  removed backend. The two metrics mean different things.
- Backend-B turns **UNHEALTHY**, then **RECOVERING**, then **HEALTHY**.
- The event log shows `BACKEND_FAILED`, `BACKEND_RECOVERING`, `BACKEND_RECOVERED`.

### 4. Load test

```powershell
scripts\test-load.bat --clients 20 --connections 120 --messages 3
```

Expected: **120/120 successful, 0 failed, 360/360 responses**. The dashboard total and
per-backend totals update live; active returns to 0 when the run ends.

### 5. Adaptive (optional if time is short)

```powershell
Invoke-RestMethod -Method Put -Uri http://localhost:8080/api/algorithm `
  -ContentType "application/json" -Body '{"algorithm":"ADAPTIVE"}'

scripts\test-load.bat --clients 1 --connections 30 --messages 1
```

Expected: an **uneven** distribution. Adaptive favours the lowest score, so the fastest
backend usually receives most connections. This is the intended behaviour, not a bug.
In the measured test with a deliberately slow 120 ms backend, the slow backend
received **0 of 60** connections.

At the end, leave the algorithm on **Adaptive**, the default.

## Recovery if something goes wrong

| Problem | Fix |
|---|---|
| Dashboard does not open | Run `scripts\status.bat`; if it fails, `scripts\start-netroute.bat` |
| Backends are not healthy | `scripts\start-backends.bat`; wait a few seconds |
| Port 7000/8080 busy | `scripts\stop-netroute.bat`, then `scripts\start-netroute.bat` |
| `demo-failover.bat` says Backend-B PID not found | `scripts\start-backends.bat`, then retry |
| Detection seems slow | It is three checks at 3 s plus connect timeout; keep explaining, it normally completes in 7–9 s |
| Load test shows a failure | Check that all three backends are `HEALTHY`; rerun once warm |
| Presentation machine is slow | Close other applications; the demo still works, only timings change |

## Do not do during the demo

- Do not run `scripts\build.bat`; it runs 49 tests and takes too long.
- Do not run `scripts\stop-backends.bat` until the very end.
- Do not edit files or restart the IDE.
- Do not claim a different number from the one on screen. The dashboard is the source
  of truth for the live run; the report contains the recorded test values.
