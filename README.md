# NetRoute — Adaptive TCP Load Balancer

NetRoute is a real Layer-4 TCP load balancer written in Java 21. It accepts TCP
connections on port `7000`, chooses a healthy backend with Round Robin, Least
Connections or a weighted Adaptive algorithm, opens a second TCP connection to that
backend, and forwards bytes in both directions. A Spring Boot dashboard on port
`8080` shows live state derived entirely from real socket activity.

There is no simulated traffic and no fake metric: every counter in the dashboard is
incremented by an actual `accept()`, `read()`, `write()` or health-check `connect()`.

```
              TCP clients
                   |
                   |  localhost:7000
                   v
        +----------------------+
        |       NetRoute       |
        |  accept + select     |
        |  health monitor      |
        |  metrics + events    |
        +----------+-----------+
                   |
      +------------+------------+
      |            |            |
      v            v            v
  Backend-A    Backend-B    Backend-C
   :9001        :9002        :9003
```

## Highlights

- **Real TCP proxy** using `ServerSocket`, `Socket`, blocking `InputStream` /
  `OutputStream`, and two relay tasks per connection (one per direction).
- **Three algorithms**: Round Robin, Least Connections, and Adaptive with a
  documented weighted score, EWMA latency and rotating tie-break.
- **Health monitoring**: real TCP connect checks, configurable interval/timeout,
  failure threshold `3`, recovery threshold `2`, states `HEALTHY`, `UNHEALTHY`,
  `RECOVERING`, `DISABLED`.
- **Automatic failover and recovery** without restarting NetRoute: unhealthy
  backends leave the pool, recovered backends return after the recovery threshold.
- **Connect-time failover**: if the chosen backend refuses a connection, NetRoute
  retries up to three distinct healthy backends and counts the reroute.
- **Live dashboard** (dark, responsive, Chart.js bundled locally): traffic chart,
  health-check latency chart, connection monitor, event log, algorithm selector,
  and add/enable/disable/remove backend controls.
- **Bounded resources**: fixed thread pools with rejection policies, a hard cap on
  concurrent connections, bounded event/connection history, and graceful shutdown.
- **49 automated tests**, including integration tests with real sockets and real
  local backends, plus a Java load-testing client.
- **No stack traces in the dashboard/API**; errors are safe JSON messages.

## Requirements

- Windows 10/11 (scripts are PowerShell + `.bat`; the Java application is portable)
- JDK 21 or newer (`java -version`)
- Maven is **not** required: the Maven wrapper (`mvnw.cmd`) is included

If `JAVA_HOME` is set, the scripts use it; otherwise they use `java` from `PATH`.

## Installation (Windows, step by step)

1. **Install JDK 21.** Download a JDK 21 build (for example Eclipse Temurin or
   Microsoft Build of OpenJDK) and install it. Set `JAVA_HOME` to the installation
   folder, for example:

   ```bat
   setx JAVA_HOME "C:\Program Files\Eclipse Adoptium\jdk-21"
   ```

   Open a **new** terminal and verify:

   ```bat
   java -version
   echo %JAVA_HOME%
   ```

   The first line must report version 21 or newer. Maven is not required because the
   Maven wrapper (`mvnw.cmd`) is included.

2. **Open a terminal in the project folder.** The folder that contains `pom.xml`,
   `mvnw.cmd`, `README.md` and `scripts\` is the project root:

   ```bat
   cd /d "C:\path\to\CN project"
   ```

3. **Build the jar and run all tests.**

   ```bat
   scripts\build.bat
   ```

   Expected: `Tests run: 49, Failures: 0, Errors: 0, Skipped: 0` and
   `BUILD SUCCESS`. The executable is `target\netroute.jar`. The first build needs
   internet access to download Maven and dependencies.

4. **Start the three demo backends.**

   ```bat
   scripts\start-backends.bat
   ```

   Expected: `Started Backend-A on port 9001`, `Backend-B` on 9002, `Backend-C` on
   9003, and `Demo backends are listening on 9001, 9002 and 9003.`

5. **Start NetRoute.**

   ```bat
   scripts\start-netroute.bat
   ```

   The dashboard opens automatically at <http://localhost:8080>. To start without a
   browser, use `scripts\start-netroute.bat -NoBrowser`.

6. **Verify the running system.**

   ```bat
   scripts\status.bat
   ```

   Expected: `System : RUNNING`, `TCP proxy : port 7000`, `Algorithm : Adaptive`,
   and three `HEALTHY` backends. The dashboard should show `3/3` healthy.

7. **Stop everything when finished.**

   ```bat
   scripts\stop-netroute.bat
   scripts\stop-backends.bat
   ```

   Expected: `NetRoute stopped gracefully`, `Ports 7000 (TCP proxy) and 8080
   (dashboard) are free`, then `Stopped 3 demo backend(s).`

If PowerShell blocks a script, the `.bat` wrappers already use
`-ExecutionPolicy Bypass`. Run the `.bat` file, not the `.ps1` file, from a normal
Command Prompt or PowerShell window. No administrator rights are required for the
default ports on a local machine.

## Quick start (Windows)

```bat
cd /d "C:\path\to\CN project"

scripts\build.bat
scripts\start-backends.bat
scripts\start-netroute.bat
```

Then open <http://localhost:8080>. The dashboard opens automatically unless you run
`start-netroute.bat -NoBrowser`.

Check status from a terminal:

```bat
scripts\status.bat
```

Run a load test:

```bat
scripts\test-load.bat
scripts\test-load.bat --clients 30 --connections 300 --messages 5
```

Demonstrate failover and automatic recovery (kills and restarts Backend-B):

```bat
scripts\demo-failover.bat
```

Stop everything:

```bat
scripts\stop-netroute.bat
scripts\stop-backends.bat
```

## Manual commands (without the scripts)

```bat
mvnw.cmd clean package
java -jar target\netroute.jar
```

The three demo backends can also be compiled and started by hand:

```bat
javac -d backend-demo\out backend-demo\BackendServer.java backend-demo\BackendA.java backend-demo\BackendB.java backend-demo\BackendC.java
java -cp backend-demo\out BackendA
java -cp backend-demo\out BackendB
java -cp backend-demo\out BackendC
```

Each backend prints `READY name=... port=...` when it is listening.

## Demo protocol

The demo backends speak newline-delimited UTF-8 text. One request line produces one
response line.

| Command | Response | Purpose |
|---|---|---|
| `PING` | `PONG <name>` | Liveness / latency |
| `INFO` | `INFO name=... port=... connections=... requests=... active=... uptime=...` | Identify the backend |
| `ECHO <text>` | `ECHO <text>` | Payload round trip |
| `DELAY <ms>` | `DELAY <ms> name=<name>` | Simulate a slow backend |
| `STATUS` | `STATUS name=... state=RUNNING active=... requests=...` | Backend self-report |
| `QUIT` | `BYE name=<name>` | Close cleanly |
| `CRASH` | `CRASHING name=<name>` | Kill the backend process (demo) |

The proxy does **not** parse or rewrite these messages. The optional
`MessageObserver` only counts `\n` bytes to report message counts and RTT for this
line-based protocol; forwarding is always byte-for-byte. Disable observation with
`netroute.proxy.message-tracking-enabled=false` for arbitrary binary traffic.

### One connection from PowerShell

```powershell
$c = New-Object System.Net.Sockets.TcpClient('localhost', 7000)
$s = $c.GetStream()
$w = New-Object System.IO.StreamWriter($s); $w.NewLine = "`n"; $w.AutoFlush = $true
$r = New-Object System.IO.StreamReader($s)
$w.WriteLine('INFO'); $r.ReadLine()
$w.WriteLine('QUIT'); $r.ReadLine()
$c.Close()
```

## REST API

All endpoints are read-only except the backend and algorithm mutations. Errors are
returned as `{timestampEpochMs, status, error, message, path}` with no stack traces.

| Method | Path | Description |
|---|---|---|
| `GET` | `/api/overview` | System status, ports, totals, uptime, thresholds |
| `GET` | `/api/backends` | All backends with state and metrics |
| `GET` | `/api/backends/{id}` | One backend |
| `POST` | `/api/backends` | Register a backend (`id`, `name`, `host`, `port`, `weight`, `enabled`) |
| `DELETE` | `/api/backends/{id}` | Remove a backend |
| `PUT` | `/api/backends/{id}/enable` | Enable; enters `RECOVERING` until checks pass |
| `PUT` | `/api/backends/{id}/disable` | Disable and remove from routing |
| `GET` | `/api/algorithm` | Current algorithm and adaptive weights |
| `PUT` | `/api/algorithm` | Switch algorithm (`{"algorithm":"ROUND_ROBIN"}`) |
| `GET` | `/api/metrics` | Traffic + connections + backends + latency |
| `GET` | `/api/metrics/traffic` | Global traffic counters and per-backend distribution |
| `GET` | `/api/metrics/connections` | Active connections and recent completed connections |
| `GET` | `/api/metrics/latency` | Response RTT and health-check latency history |
| `GET` | `/api/health` | Health summary and per-backend state |
| `GET` | `/api/health/history?limit=120` | Per-backend health-check samples |
| `GET` | `/api/events?limit=50` | Newest events first |
| `POST` | `/api/admin/shutdown` | Graceful shutdown; loopback callers only |

The shutdown endpoint exists so `scripts\stop-netroute.bat` can request a graceful
stop while the JVM runs in a hidden window. It rejects non-loopback callers and is
not intended as a remote administration API.

Example:

```powershell
Invoke-RestMethod http://localhost:8080/api/overview | Format-List
Invoke-RestMethod http://localhost:8080/api/health | ConvertTo-Json -Depth 4
```

## Configuration

Defaults live in `src/main/resources/application.yml`. The optional
`config/netroute.yml` is imported when NetRoute runs from the project root and can
override any value.

| Key | Default | Meaning |
|---|---|---|
| `netroute.proxy.port` | `7000` | TCP listener port (`0` = ephemeral) |
| `netroute.proxy.connect-timeout-ms` | `2000` | Backend connect timeout |
| `netroute.proxy.client-idle-timeout-ms` | `120000` | Socket read timeout; `0` disables |
| `netroute.proxy.client-threads` | `100` | Connection-setup pool |
| `netroute.proxy.client-queue-capacity` | `300` | Setup queue bound |
| `netroute.proxy.relay-threads` | `400` | Relay pool (2 tasks per connection) |
| `netroute.proxy.relay-queue-capacity` | `2000` | Relay queue bound |
| `netroute.proxy.max-concurrent-connections` | `200` | Hard connection cap |
| `netroute.proxy.shutdown-grace-ms` | `5000` | Grace period for open connections |
| `netroute.proxy.buffer-size` | `8192` | Relay buffer bytes |
| `netroute.proxy.message-tracking-enabled` | `true` | Count lines / RTT for the demo protocol |
| `netroute.health.interval-ms` | `3000` | Time between health-check ticks |
| `netroute.health.timeout-ms` | `1000` | TCP connect timeout for checks |
| `netroute.health.failure-threshold` | `3` | Consecutive failures to `UNHEALTHY` |
| `netroute.health.recovery-threshold` | `2` | Consecutive successes to `HEALTHY` |
| `netroute.health.threads` | `4` | Parallel check workers |
| `netroute.health.history-size` | `120` | Samples kept per backend |
| `netroute.balancing.algorithm` | `ADAPTIVE` | `ROUND_ROBIN`, `LEAST_CONNECTIONS`, `ADAPTIVE` |
| `netroute.balancing.adaptive.connection-weight` | `1.0` | Load term weight |
| `netroute.balancing.adaptive.latency-weight` | `1.0` | Latency term weight |
| `netroute.balancing.adaptive.latency-baseline-ms` | `10.0` | Latency normalizer |
| `netroute.balancing.adaptive.health-penalty` | `100.0` | Defensive penalty for non-healthy |
| `netroute.backends[]` | A/B/C on 9001–9003 | Startup backend definitions |

`relay-threads` must be at least `2 × max-concurrent-connections`; startup fails
fast if that invariant is violated. Invalid ports, thresholds and backend
definitions are rejected by Bean Validation.

## Project layout

```
.
├── backend-demo/                 standalone demo backends + protocol
├── config/netroute.yml           optional external configuration
├── docs/
│   ├── architecture.md
│   ├── networking-concepts.md
│   ├── algorithms.md
│   ├── testing.md
│   ├── viva-questions.md
│   ├── project-report.md         submission report
│   ├── demo-script.md            5-minute presentation sequence
│   └── screenshots/              screenshots captured for the report
├── scripts/                      Windows start/stop/status/load/failover scripts
├── src/main/java/com/netroute/
│   ├── api/                      REST controllers + DTOs + error handling
│   ├── backend/                  registry, validation, exceptions
│   ├── balancing/                strategies + algorithm manager
│   ├── config/                   typed configuration + validation
│   ├── events/                   bounded event log
│   ├── health/                   scheduled TCP health checks
│   ├── loadtest/                 Java load-testing client
│   ├── metrics/                  counters + connection tracker
│   ├── model/                    backend state machine + records
│   ├── proxy/                    TCP listener, relay, message observer
│   └── service/                  application facade
├── src/main/resources/static/    dashboard (HTML/CSS/JS + bundled Chart.js)
├── src/test/java/                unit + socket integration + API tests
├── mvnw / mvnw.cmd               Maven wrapper
└── pom.xml
```

## Tests

```bat
mvnw.cmd test
```

49 tests cover the three algorithms, configuration validation, the backend state
machine, registry behaviour, real socket proxying, Round Robin and Least Connections
distribution, failure/recovery, all-backends-down behaviour, concurrent clients,
graceful shutdown/port release, and the REST API. See
[`docs/testing.md`](docs/testing.md) for the full matrix and measured results.

## Documentation

- [`docs/architecture.md`](docs/architecture.md) — components, lifecycle, threading,
  failover, shutdown and design trade-offs
- [`docs/networking-concepts.md`](docs/networking-concepts.md) — TCP and load-balancing
  theory behind the implementation
- [`docs/algorithms.md`](docs/algorithms.md) — Round Robin, Least Connections and the
  Adaptive formula with worked examples
- [`docs/testing.md`](docs/testing.md) — test strategy, commands, verification log and
  the final submission test summary
- [`docs/viva-questions.md`](docs/viva-questions.md) — 75 viva / interview questions
  with answers
- [`docs/project-report.md`](docs/project-report.md) — complete college project report
- [`docs/demo-script.md`](docs/demo-script.md) — 5-minute presentation sequence

## What to submit

Submit the source project and the documentation; build output and runtime state are
regenerated. The exact list is:

```
README.md
pom.xml
mvnw
mvnw.cmd
.mvn/wrapper/maven-wrapper.properties
.gitignore
config/netroute.yml
src/main/java/...              (all application sources)
src/main/resources/application.yml
src/main/resources/static/...  (dashboard HTML, CSS, JS and favicon)
src/test/java/...              (all test sources)
backend-demo/*.java
scripts/*.bat
scripts/*.ps1
docs/architecture.md
docs/networking-concepts.md
docs/algorithms.md
docs/testing.md
docs/viva-questions.md
docs/project-report.md
docs/demo-script.md
docs/screenshots/              (captured screenshots; see its README)
target/netroute.jar            (optional: ready-to-run jar)
```

Do **not** submit generated or machine-specific files: `logs/`, `netroute.out.log`,
`netroute.err.log`, `netroute.pid`, `backend-demo/out/`, `backend-demo/logs/`,
`backend-demo/run/`, `target/classes/`, `target/test-classes/`, or
`target/surefire-reports/`. If the
examiner wants a clean source-only archive, omit `target/` entirely and run
`scripts\build.bat` on the presentation machine.

## Final submission checklist

- [ ] Fill in the student, guide and college fields in `docs/project-report.md`.
- [ ] Run `scripts\build.bat` and confirm `BUILD SUCCESS` with 49 tests.
- [ ] Confirm `target\netroute.jar` exists.
- [ ] Run `scripts\start-backends.bat` and confirm ports 9001–9003 are listening.
- [ ] Run `scripts\start-netroute.bat` and confirm `3/3 healthy` on the dashboard.
- [ ] Run `scripts\status.bat` and confirm `RUNNING`, port 7000 and the three backends.
- [ ] Verify Round Robin, Least Connections and Adaptive as described in
      `docs/demo-script.md`.
- [ ] Run `scripts\demo-failover.bat` and confirm failure, avoidance and recovery.
- [ ] Capture the screenshots listed in `docs/screenshots/README.md` and insert them in
      the report.
- [ ] Read the 75 questions in `docs/viva-questions.md`.
- [ ] Run `scripts\stop-netroute.bat` and `scripts\stop-backends.bat`; confirm the
      ports are free.
- [ ] Remove `logs\`, `netroute.pid`, `backend-demo\out\`, `backend-demo\logs\`,
      `backend-demo\run\` and generated `target\` subfolders before archiving.
- [ ] Keep one backup copy of the source and one of `target\netroute.jar`.

## Troubleshooting

| Symptom | Fix |
|---|---|
| `Port 7000 already in use` | Run `scripts\stop-netroute.bat`, or change `netroute.proxy.port` |
| Dashboard unreachable | Check `logs\netroute.err.log`; wait for startup; run `scripts\status.bat` |
| Backends show `UNHEALTHY` | Start them with `scripts\start-backends.bat`; check ports 9001–9003 |
| `mvnw.cmd` cannot find Java | Set `JAVA_HOME` to a JDK 21+ installation |
| Dashboard shows no traffic | Open a TCP connection to port `7000`, not `8080`; the dashboard only displays |
| New backend stays `RECOVERING` | It must pass `recovery-threshold` real TCP checks first |

## Design notes

- NetRoute is **not** an HTTP reverse proxy. It has no HTTP parser and can forward
  arbitrary TCP payloads. The demo protocol exists only to make routing visible.
- Backends declared at startup start optimistically `HEALTHY` so the first client
  does not wait for a check tick; backends added or enabled at runtime start
  `RECOVERING` and require the recovery threshold.
- Health checks open a real TCP connection and close it immediately after the
  handshake. A successful connect proves the listener and accept path work; it does
  not prove application-level correctness (see limitations in the docs).
- Every accepted connection is finalized exactly once: metrics decrement, the
  backend active counter decrements, the record moves to the recent list, and the
  event log records the outcome.
  ## 📸 Project Screenshots

### System Dashboard
![NetRoute Dashboard](dashboard.png)

### Backend Health Monitoring
![Backend Health](backend-health.png)

###Graph
![Graph Data](graph.png)
