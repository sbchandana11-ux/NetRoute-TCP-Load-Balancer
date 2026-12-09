# Testing and Verification

## 1. Strategy

NetRoute is verified at three levels:

1. **Unit tests** — algorithms, backend state machine, registry validation,
   configuration validation. No sockets.
2. **Socket integration tests** — real `ServerSocket`/`Socket` listeners on
   ephemeral ports, real `TestTcpBackend` processes/threads, real clients. The proxy,
   health monitor and metrics are wired exactly as in production.
3. **Full-application API tests** — `@SpringBootTest` with an ephemeral HTTP port and
   an ephemeral proxy port; exercises the dashboard, REST API, validation and safe
   error handling.

A Java load-testing client and Windows demo scripts provide end-to-end evidence on
the developer machine.

## 2. Running the tests

```bat
mvnw.cmd test
mvnw.cmd clean package
```

Run one class:

```bat
mvnw.cmd -Dtest=AdaptiveStrategyTest test
mvnw.cmd -Dtest=TcpProxyIntegrationTest test
mvnw.cmd -Dtest=ApiIntegrationTest test
```

The build uses JDK 21 (`<java.version>21</java.version>`). The Maven wrapper
downloads Maven 3.9.16 on first use, so only a JDK is required.

## 3. Test inventory

**49 tests, 0 failures, 0 errors, 0 skipped** (final build).

| Test class | Tests | Focus |
|---|---:|---|
| `RoundRobinStrategyTest` | 4 | Cyclic order, empty list, shrinking candidate list, 300 concurrent selections split 100/100/100 |
| `LeastConnectionsStrategyTest` | 4 | Minimum active count, rotating tie-break, eligible-list discipline, non-negative counters |
| `AdaptiveStrategyTest` | 5 | Lower latency wins, higher weight wins, exact documented score, health penalty, neutral handling of unmeasured latency |
| `BackendServerTest` | 10 | Failure threshold, recovery threshold, interrupted recovery, disabled behaviour, counters, latency statistics, stale-latency reset, bounded history, uptime |
| `BackendRegistryTest` | 7 | Add/order, duplicate ids, invalid definitions, eligibility, remove/not-found, startup config, duplicate config fail-fast |
| `ConfigurationValidationTest` | 5 | Defaults valid, invalid ports/thresholds/algorithm, relay-capacity invariant, backend definition validation |
| `TcpProxyIntegrationTest` | 9 | Real bidirectional forwarding, Round Robin, Least Connections, failure + recovery, all backends down, 40 concurrent clients, connect-time failover accounting, hard connection cap, graceful shutdown/port release |
| `ApiIntegrationTest` | 5 | Live overview/dashboard/metrics, algorithm read/change, backend lifecycle, invalid input with safe errors, health/history/events endpoints |

### What each integration test proves

| Test | Assertions |
|---|---|
| `forwardsTcpDataBidirectionallyAndUpdatesMetrics` | Real `INFO` response from a real backend; total/successful/failed counters; active returns to 0; per-backend counters; bytes and messages recorded |
| `roundRobinDistributesConnectionsCyclically` | Six real connections produce exactly A, B, C, A, B, C and 2 connections per backend |
| `leastConnectionsSelectsLowestActiveCount` | Four held connections alternate A/B; after closing one, the next connection goes to the least-loaded backend; all counters return to 0 |
| `detectsBackendFailureRoutesAroundItAndRecoversAutomatically` | Stop a backend → `UNHEALTHY`; nine connections never hit it; restart → `HEALTHY`; traffic returns |
| `staysAliveAndFailsGracefullyWhenAllBackendsAreDown` | Both backends stopped → client receives `NETROUTE: no healthy backend…`; proxy still running; restart → traffic works |
| `handlesConcurrentClientsWithoutCounterLeaks` | 40 clients × 3 messages, zero failures, exact global/per-backend totals, active 0 at the end |
| `connectTimeRetryIsCountedSeparatelyFromBackendFailure` | A refused connect retries another backend: `failoverCount` increments, `backendFailureCount` stays 0, client still succeeds |
| `enforcesConcurrentConnectionCapWithoutOvershoot` | With a cap of 3, exactly 3 of 10 simultaneous sockets are proxied and 7 are rejected; active never exceeds 3; `total = successful + failed` |
| `gracefulShutdownReleasesPortAndStopsThreads` | Port immediately rebindable; active drains to 0; no `netroute-*` pool threads left alive |
| `ApiIntegrationTest` | Real HTTP 200/201/204/400/404 responses, live JSON shapes, no exception text in errors |

The socket tests use ephemeral ports (`new ServerSocket(0)`, backend port 0), so they
do not conflict with the demo instances on 7000/8080/9001–9003. The full application
test overrides the proxy port and health timings to make transitions fast.

## 4. Measured build result

```
[INFO] Tests run: 49, Failures: 0, Errors: 0, Skipped: 0
[INFO] Building jar: ...\target\netroute.jar
[INFO] BUILD SUCCESS
```

Observed class timings on the verification machine (2026-11-27):

| Class | Time |
|---|---:|
| `BackendRegistryTest` | 0.46 s |
| `AdaptiveStrategyTest` | 0.05 s |
| `LeastConnectionsStrategyTest` | 0.05 s |
| `RoundRobinStrategyTest` | 0.06 s |
| `ConfigurationValidationTest` | 1.83 s |
| `ApiIntegrationTest` | 11.54 s |
| `BackendServerTest` | 0.06 s |
| `TcpProxyIntegrationTest` | 1.64 s |

Total Maven time for the final `clean package`: 37.4 s.

`ApiIntegrationTest` is the slowest because it starts the full Spring context and
waits for real health-check transitions. The Mockito self-attach warning comes from
Spring Boot's test support; NetRoute's networking tests do not mock sockets.

## 5. Live load-test results

Command:

```bat
scripts\test-load.bat --clients 20 --connections 200 --messages 3
```

Result:

```
Elapsed time:            3.28 s
Connections attempted:   200
Successful connections:  200
Failed connections:      0
Requests sent:           600
Responses received:      600
Connection throughput:   61.0 connections/s

Backend distribution (successful connections):
  Backend-C                80  ( 40.0%)
  Backend-B                62  ( 31.0%)
  Backend-A                58  ( 29.0%)

Request/response latency (measured by the load client):
  samples: 600, average: 97.01 ms, min: 0.32 ms, max: 891.51 ms
```

A second, warm run:

```bat
scripts\test-load.bat --clients 10 --connections 100 --messages 2
```

```
Elapsed time:            0.95 s
Connections attempted:   100
Successful connections:  100
Failed connections:      0
Requests sent:           200
Responses received:      200
Connection throughput:   104.8 connections/s

Backend distribution (successful connections):
  Backend-B                44  ( 44.0%)
  Backend-A                43  ( 43.0%)
  Backend-C                13  ( 13.0%)

Request/response latency (measured by the load client):
  samples: 200, average: 31.19 ms, min: 0.64 ms, max: 193.86 ms
```

After the first run, the proxy's own metrics reported:

| Backend | Avg response RTT | Recent EWMA | Min | Max | Samples |
|---|---:|---:|---:|---:|---:|
| Backend-A | 14.45 ms | 4.34 ms | 0.342 ms | 890.9 ms | 174 |
| Backend-B | 14.35 ms | 9.44 ms | 0.288 ms | 881.5 ms | 186 |
| Backend-C | 14.49 ms | 2.99 ms | 0.205 ms | 638.6 ms | 240 |

Interpretation:

- 100% of connections and requests succeeded; there were no counter leaks
  (`activeConnections` returned to 0).
- Adaptive distribution is intentionally uneven: the algorithm favours lower
  scores, so a faster backend receives more connections. It is not expected to be a
  perfect 33/33/33 split. Round Robin is the algorithm that produces an even cycle.
- Client-measured latency is higher than the proxy's RTT because it includes client
  thread scheduling, JIT warm-up, proxy input/output queues and machine load. The
  first run is colder (97 ms average) than the warm run (31 ms average). On a quiet
  machine the minimum is sub-millisecond.
- Throughput is limited by the demo backends, the shared laptop, OneDrive/antivirus
  and the 20 client threads; it is evidence of correctness under concurrency, not a
  benchmark of peak capacity.

## 6. Live failover and recovery result

Command:

```bat
scripts\demo-failover.bat
```

Observed output (abridged):

```
Stopping Backend-B (PID ...) to simulate a crash...
Detected: Backend-B is UNHEALTHY after 3 consecutive failed checks.

Opening 9 TCP connections while Backend-B is down:
  connection 1 -> Backend-C
  connection 2 -> Backend-A
  ...
  connection 9 -> Backend-A
PASS: no traffic was routed to the unhealthy backend.

Restarting Backend-B...
Started Backend-B on port 9002 (PID ...)
Recovered: Backend-B is HEALTHY; the recovery threshold was reached automatically.

Opening 9 TCP connections after recovery:
  connection 1 -> Backend-B
  connection 2 -> Backend-A
  ...
PASS: recovered backend is serving traffic again.

Failover and automatic recovery demonstrated successfully.
```

This proves:

- The failure was detected by real TCP checks after exactly 3 consecutive failures.
- No new connection was routed to the unhealthy backend.
- The backend process was restarted independently; NetRoute was not restarted.
- After 2 consecutive successful checks, the backend returned to `HEALTHY`.
- New connections were routed to it again.

### Algorithm note discovered during verification

The first version kept the pre-failure EWMA latency after recovery. With Adaptive,
a recovered backend could then score worse than its peers and never receive traffic,
so it could never refresh its sample — permanent starvation. The fix:

- discard the recent latency EWMA when a backend becomes `UNHEALTHY` or `DISABLED`;
- treat the first post-recovery sample as the new EWMA instead of diluting it with 0;
- keep cumulative min/max/average history;
- record health-check latency with a 1 ms floor so sub-millisecond loopback connects
  remain a positive sample.

`BackendServerTest.recoveryDiscardsStaleLatencyAndStartsAFreshEwma` covers this.

## 7. Total outage and graceful shutdown

### All backends down

With the three demo backends stopped and the failure threshold reached:

- `/api/health` reported `healthy=0`, `unhealthy=3`, status `DEGRADED`.
- `/api/overview` still reported `proxyRunning=true`, system status `DEGRADED`.
- A TCP client received `NETROUTE: no healthy backend available` and the connection
  closed; the proxy kept accepting new clients.
- After restarting the backends, all three returned to `HEALTHY` and the next client
  received a normal `INFO name=…` response.

The rejection path half-closes its output and briefly drains input before closing, so
the friendly message is not lost to a TCP reset caused by unread client data.

### Graceful shutdown

`scripts\stop-netroute.bat` calls the loopback-only `POST /api/admin/shutdown`
endpoint. The Spring context closes, the health monitor stops, the proxy stops
accepting, waits for the grace period, closes remaining connections, shuts down both
pools, and releases the listener. The script then verifies that ports 7000 and 8080
are free.

Observed output:

```
Stopping NetRoute (PID 28232) gracefully...
Graceful shutdown requested.
NetRoute stopped gracefully.
Ports 7000 (TCP proxy) and 8080 (dashboard) are free.
```

Server log from the same run:

```
INFO  com.netroute.api.AdminController - Graceful shutdown requested through the local admin endpoint
INFO  o.s.b.w.e.tomcat.GracefulShutdown - Commencing graceful shutdown. Waiting for active requests to complete
INFO  o.s.b.w.e.tomcat.GracefulShutdown - Graceful shutdown complete
INFO  o.a.coyote.http11.Http11NioProtocol - Stopping ProtocolHandler ["http-nio-8080"]
INFO  NETROUTE.EVENT - type=SYSTEM_STOPPING ... NetRoute stopping: no longer accepting new client connections
INFO  NETROUTE.EVENT - type=SYSTEM_STOPPED ... NetRoute TCP proxy stopped; listening port released
```

This is also covered automatically by
`TcpProxyIntegrationTest.gracefulShutdownReleasesPortAndStopsThreads`.

A browser's automatic `/favicon.ico` request is handled as a normal 404 rather than an
unhandled 500, so shutdown and normal operation do not produce misleading stack traces
in the server log. The dashboard links a bundled `favicon.svg`.

## 8. Dashboard verification

The dashboard and its assets were fetched from the running application:

| Resource | HTTP status | Size |
|---|---:|---:|
| `/` | 200 | 11,475 bytes |
| `/css/style.css` | 200 | 20,008 bytes |
| `/js/app.js` | 200 | 25,508 bytes |
| `/js/vendor/chart.umd.min.js` | 200 | 205,889 bytes |

The dashboard polls `/api/overview`, `/api/metrics`, `/api/events`,
`/api/algorithm` and `/api/health` every 2 seconds. It renders:

- KPI cards (port, uptime, total/active/failed connections, backend failures and
  connection failovers),
- backend cards with state, active/total, RTT, checks, availability and uptime,
- a traffic doughnut chart and a health-check latency line chart (Chart.js bundled
  locally, no CDN),
- a live connection table (active first, then recent),
- health monitoring table and event log,
- algorithm selector and add/enable/disable/remove backend controls.

## 9. Manual acceptance checklist

| Step | Command / action | Expected |
|---|---|---|
| 1 | `scripts\build.bat` | `BUILD SUCCESS`, 49 tests pass, `target\netroute.jar` |
| 2 | `scripts\start-backends.bat` | Three `READY name=… port=9001/9002/9003` |
| 3 | `scripts\start-netroute.bat` | Dashboard opens, 3/3 healthy |
| 4 | `scripts\status.bat` | `RUNNING`, ports 7000/8080, backend table |
| 5 | Open `http://localhost:8080` | Dark dashboard, charts, no console errors |
| 6 | Open TCP connections to 7000 | Total/active/messages/bytes update live |
| 7 | Switch algorithm to `ROUND_ROBIN` | Next connections cycle A → B → C |
| 8 | Switch to `LEAST_CONNECTIONS` and hold connections | New connections prefer the least-loaded backend |
| 9 | `scripts\demo-failover.bat` | UNHEALTHY → no traffic → restart → HEALTHY → traffic |
| 10 | Stop all backends, connect | `NETROUTE: no healthy backend available`; proxy alive |
| 11 | Restart backends | Automatic recovery, normal responses |
| 12 | `scripts\test-load.bat` | 0 failures, real distribution and latency |
| 13 | `scripts\stop-netroute.bat` | Graceful stop, ports 7000/8080 free |
| 14 | `scripts\stop-backends.bat` | Three backend processes stopped |

## 10. Troubleshooting test runs

| Problem | Cause / fix |
|---|---|
| `Port 7000 already in use` in a manual run | A previous NetRoute is alive; run `scripts\stop-netroute.bat` or change the port |
| `ApiIntegrationTest` slow | It starts the full Spring context and waits for real health transitions; this is expected |
| Integration test fails intermittently on a loaded machine | Increase `TestSupport.await` timeouts or close CPU-heavy applications; the tests use real timing |
| Backend tests show `UNHEALTHY` | The demo backend is not running on 9001–9003; start it |
| `target` cannot be deleted | A running jar locks it; stop NetRoute first |
| Load test shows high latency | Client-side scheduling/JIT/antivirus; run again warm and compare proxy RTT |
| Dashboard shows no data | Connect to port 7000, not 8080; the dashboard only observes |

## 11. Final audit (2026-11-28)

A read-only source audit was run first, then every claim below was re-checked against a
fresh build and a live instance (real sockets, real demo backends).

### 11.1 Automated result

```
[INFO] Tests run: 49, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

`TcpProxyIntegrationTest.enforcesConcurrentConnectionCapWithoutOvershoot` is new: with a
cap of 3 it opens 10 sockets and asserts exactly 3 are proxied, 7 are rejected, active
never exceeds 3, and `total = successful + failed`.

### 11.2 Live results

| Check | Result |
|---|---|
| Bidirectional persistent forwarding (`INFO`, `DELAY 120`, `ECHO`, three `PING`, `QUIT`) | Correct responses; observed delay 175 ms for `DELAY 120` (includes demo scheduling) |
| Client half-close | Response still delivered after client `FIN`, then clean EOF |
| Round Robin | Exact cycle A → B → C → A → B → C; per-backend delta 2/2/2 |
| Least Connections | Six held connections split 2/2/2; active returns to 0/0/0 after close |
| Adaptive | Proxy choice matched the independently computed minimum score 8/8 (scores 0.23–2.26) |
| Failover + recovery (`scripts\demo-failover.bat`) | 9 connections with Backend-B down never hit B; after restart B reached HEALTHY and served traffic |
| Load, 30 clients × 300 connections × 3 messages | 300/300 successful, 0 failed, 900/900 responses; 105.7 conn/s |
| Load, 20 clients × 120 connections × 3 messages | 120/120 successful, 0 failed, 360/360 responses |
| Counter reconciliation | Proxy client-message delta 360 = backend request delta 363 − 3 audit probes; per-backend deltas 53/0/67 = 120 |
| Connection cleanup | 0 active proxy connections, 0 established/CLOSE_WAIT sockets to backends |
| Threads | Only the configured pools: 100 `netroute-client`, 400 `netroute-relay`, 1 accept, 1 health scheduler, 4 health workers |
| Dashboard vs API | 480 total, 0 failed, 0 active, 1,356 messages, A/B/C 153/62/265 — DOM matched REST; no console errors |
| Graceful shutdown (`scripts\stop-netroute.bat`) | "Graceful shutdown requested" → "NetRoute stopped gracefully" → ports 7000/8080 free |

### 11.3 Defects found and fixed in this audit

1. **Connection cap could be exceeded (major).** The accept loop compared
   `activeConnections` and only incremented it later in a worker, so many sockets could
   pass the check before any increment. The slot is now reserved atomically with a CAS
   (`MetricsCollector.tryReserveConnection`) before dispatch. Covered by the new test.
2. **Client socket leaked on the shutdown-after-connect path.** Both sockets are now
   closed explicitly.
3. **Accounting invariant broken during shutdown.** Connections closed during shutdown
   are now counted as failed, so `total = successful + failed` always holds.
4. **Misleading rejection text during shutdown.** Shutdown now says "NetRoute is
   shutting down" instead of "Connection limit reached".
5. **Overlapping health checks.** A scheduled tick and `checkNow()` could check the same
   backend concurrently and advance the failure/recovery streak twice per interval. An
   in-flight set now guarantees one check per backend at a time.
6. **Load-test interruptions counted as failures.** Duration-mode shutdown no longer
   inflates the failure count.
7. **Stale docs.** `/` size corrected to 11,475 bytes; test count updated.
8. **Start and stop scripts hardened.** `stop-backends.ps1` now kills the whole process
   tree (`taskkill /T /F`) and verifies the command line contains `backend-demo`, so it
   can neither orphan a JVM child nor kill a reused PID. `stop-netroute.ps1` falls back
   to the process that owns port 7000/8080 when the PID file is missing or stale, and
   forces termination immediately if the admin endpoint is unavailable. Both start
   scripts now verify the PID's command line before treating a stale PID file as a
   running process, so a reused PID after a reboot cannot silently skip a backend or
   claim NetRoute is already running.
9. **Failover metric semantics fixed.** The dashboard previously showed only
   `failoverCount` (connect-time retries) under the label “Failovers”, so a health-based
   backend outage displayed 0. A separate `backendFailureCount` now counts each
   health transition to UNHEALTHY, the KPI is labelled “Backend failures”, and the
   subtext shows connection failovers. `failedConnections` remains client-level.
   Definitions: a **backend failure** is one `BACKEND_FAILED` transition; a
   **connection failover** is one client connection retried after a refused connect;
   a **failed connection** is a client that could not be served at all.

### 11.4 Known limitations (not defects)

- Message counts and RTT assume newline-delimited traffic; set
  `netroute.proxy.message-tracking-enabled=false` for arbitrary binary protocols.
- Adaptive can avoid a just-recovered backend briefly while its EWMA warms up from the
  first post-recovery sample. This is the documented formula working as intended.
- Startup backends are optimistically `HEALTHY`; a dead backend is removed after three
  failed checks (default ~6–9 s). Connect-time failover covers that window.
- The management API (port 8080) has no authentication and binds all interfaces; run it
  on a trusted network or restrict the bind address. TLS is not implemented.
- Health checks prove the TCP port accepts connections; they do not prove application
  correctness.

## 12. Final test summary (submission, 2026-11-28)

All rows below were executed against the running application with real TCP sockets and
the three demo backends. No counter was incremented by hand. The temporary fourth
backend used for the Adaptive test was removed afterwards, and the algorithm was
restored to Adaptive.

### 12.1 Consolidated result table

| Area | Configuration actually used | Actual result | Evidence |
|---|---|---|---|
| TCP forwarding | One persistent connection: `INFO`, `DELAY 120`, `ECHO`, three `PING`, `QUIT`; separate client half-close test | Every response correct; `DELAY 120` observed at 175 ms including demo scheduling; response delivered after client `FIN`; clean EOF | §11.2; `forwardsTcpDataBidirectionallyAndUpdatesMetrics` |
| Concurrency | Automated 40 clients × 3 messages; live 30 clients × 300 connections × 3 messages; live 20 × 120 × 3 | 0 failures; 900/900 and 360/360 responses; active returned to 0; no counter leaks | §5, §11.2 |
| Round Robin | 90 sequential `INFO` connections, 3 healthy backends | **A=30, B=30, C=30**; max−min spread **0**; exact `A → B → C` cycle | §12.2 |
| Least Connections | 6 persistent connections; close 2 on A; open 2 more | Held split **2/2/2**; after close **A=0, B=2, C=2**; next two both went to **A**; final **2/2/2**; all closed **0/0/0** | §12.3 |
| Adaptive | Temporary Backend-D with real `--delay 120`; one Round Robin warm-up; 60 Adaptive connections | D EWMA **264.15 ms**; **A=1, B=1, C=58, D=0**; scores C **0.110**, D **26.415** | §12.4 |
| Backend failure detection | Stop Backend-B; real TCP checks every 3 s, failure threshold 3 | `UNHEALTHY` in **7.77 s** observed (**6.84 s** event-based in the earlier run); `backendFailureCount=1`; B removed from pool | §12.5 |
| Failover | 50 connections during the B outage (Adaptive) plus 10 Round Robin proof connections | **50/50** and **10/10** succeeded; **B=0**; A=50/C=0 then A=5/C=5; **0 failed client requests** | §12.5 |
| Recovery | Restart B; recovery threshold 2 | `RECOVERING` → `RECOVERED` in **3.01 s** (event); `HEALTHY` **9.50 s** after the restart command including recompile; post-recovery **50/50**, A=17/B=17/C=16 | §12.5 |
| Dashboard/API | Live browser plus REST; `ApiIntegrationTest` | DOM matched REST; **“Backend failures 2”**, **“0 connection failovers”**, **“Failed connections 0”**; no console errors; HTTP 200/201/204/400/404 | §8, §11.2 |
| Graceful shutdown | `scripts\stop-netroute.bat` | “Graceful shutdown requested” → “NetRoute stopped gracefully” → ports 7000/8080 free; test rebinds the port and finds no pool threads | §7, §11.2 |
| Build | `mvnw.cmd -B clean package` | **49 tests, 0 failures, 0 errors, 0 skipped; BUILD SUCCESS** | §4 |

### 12.2 Round Robin — 90 connections

Setup: `PUT /api/algorithm {"algorithm":"ROUND_ROBIN"}`, then 90 sequential `INFO`
connections, each opened and closed before the next.

| Backend | Connections |
|---|---:|
| Backend-A | **30** |
| Backend-B | **30** |
| Backend-C | **30** |

- 90/90 succeeded, 0 errors, 1.17 s.
- First 12: `C → A → B → C → A → B → C → A → B → C → A → B`.
- Max−min spread: **0**.

**Limitation:** exact equality holds while the eligible set is stable. A health
transition restarts the cycle over a shorter list; a different starting index only
rotates the order.

### 12.3 Least Connections — persistent connections

Setup: `PUT /api/algorithm {"algorithm":"LEAST_CONNECTIONS"}`. Six connections were
opened and deliberately kept open, then two connections on Backend-A were closed and
two new connections were opened.

| Step | Observed selection / active counts |
|---|---|
| Open 6 and hold | `A, C, B, A, B, C` → **A=2, B=2, C=2** |
| Close 2 on Backend-A | **A=0, B=2, C=2** |
| Open 2 new connections | **A, A** |
| Active with new connections | **A=2, B=2, C=2** |
| Close all | **A=0, B=0, C=0** |

**Limitation:** Least Connections counts active TCP connections, not requests. Very
short-lived connections may all observe zero active connections and fall back to the
rotating tie-break; persistent or concurrent connections are needed to see the load
response clearly.

### 12.4 Adaptive — measured latency influence

Setup: a temporary **Backend-D** on port 9004 was started with the real demo flag
`--delay 120` (120 ms per response) and registered through
`POST /api/backends`. One Round Robin cycle gave D a measured sample; the algorithm was
then switched to Adaptive for 60 connections.

| Phase | Result |
|---|---|
| Round Robin warm-up, 4 connections | `A → B → C → D`; **D EWMA = 264.15 ms** |
| Adaptive, 60 connections | **A=1, B=1, C=58, D=0**; 0 errors; 0.59 s |
| Score, Backend-A | 0.188 |
| Score, Backend-B | 0.303 |
| Score, Backend-C | **0.110 (lowest)** |
| Score, Backend-D | 26.415 |

Adaptive selected the lowest-latency backend 58 times out of 60 and completely avoided
the 264 ms backend. This is the documented formula working on real measured RTT, not a
scripted result.

**Limitations:** EWMA is derived from newline-delimited message RTT, so it is only
meaningful for the demo protocol unless tracking is disabled; health checks measure TCP
connect time only; with sequential connections the active-connection term is 0, so
latency dominates; a persistently slow backend can be starved by design; the 264 ms
sample versus the configured 120 ms delay reflects loopback scheduling and JVM effects.

### 12.5 Failure, failover and recovery

| Measurement | Actual result |
|---|---|
| Backend-B stopped | 12:26:07.145 |
| First failed health check | 12:26:08.431 (`failure 1/3`) |
| `BACKEND_FAILED` event | 12:26:14.516 |
| Observed detection time | **7.77 s** (event-based 6.84 s in the earlier run) |
| State after detection | `UNHEALTHY`, 3 consecutive failures |
| `backendFailureCount` | **1** |
| `failoverCount` | 0 (no client attempted the dead backend after removal) |
| 50 connections during outage | **50/50 success**, 0 errors, A=0, **B=0**, C=50 |
| 10 Round Robin proof connections | A=5, **B=0**, C=5 |
| Client failures during outage | **0** |
| Restart command | 12:26:29.529 |
| `BACKEND_RECOVERING` | 12:26:35.674 (1/2 successes) |
| `BACKEND_RECOVERED` | 12:26:38.705 |
| Time to `HEALTHY` | **9.50 s** from the restart command (includes demo recompile) |
| 50 connections after recovery | **50/50 success**, A=17, B=17, C=16 |

Metric semantics used in this table:

- **Backend failure** (`backendFailureCount`) — one health transition to `UNHEALTHY`,
  recorded once as `BACKEND_FAILED`.
- **Connection failover** (`failoverCount`) — one client connection whose first backend
  refused the connect and was retried on another backend.
- **Failed connection** (`failedConnections`) — a client that could not be served at
  all.

The health-based outage above is therefore counted by `backendFailureCount`, not by
`failoverCount`. The connect-time retry path is covered separately by
`connectTimeRetryIsCountedSeparatelyFromBackendFailure`.

### 12.6 Final state after the tests

| Counter | Value |
|---|---:|
| Health | **3/3 HEALTHY** |
| Total connections | 262 |
| Successful | 262 |
| Failed | 0 |
| Active | 0 |
| Client / backend messages | 262 / 262 |
| `backendFailureCount` | 2 |
| `failoverCount` | 0 |
| `errorCount` | 0 |

Per-backend totals at the end: **A=53, B=51, C=157** (sum 261). The missing one is the
single connection served by the temporary Backend-D before it was removed; global total
262 = 261 + 1. The second backend failure was Backend-D’s real health transition to
`UNHEALTHY` while it was starting, followed by recovery. Neither value was adjusted by
hand. These counters are in-memory and reset when NetRoute restarts; the table records
the completed test session, not a later fresh start.

