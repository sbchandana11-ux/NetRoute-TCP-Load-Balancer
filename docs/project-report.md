# NetRoute: An Adaptive TCP Load Balancer with Health Monitoring and Automatic Failover

## College Project Report

| Field | Details |
|---|---|
| Project title | NetRoute — Adaptive TCP Load Balancer |
| Student name | [Your name] |
| Roll number | [Your roll number] |
| Class / semester | [Your class and semester] |
| Project guide | [Guide name] |
| College | [College name] |
| Academic year | [Academic year] |
| Submission date | [Date] |

---

## Abstract

Modern network services are rarely served by a single machine. Even a small
application is usually deployed on several backends so that one failure does not stop
the service and so that traffic can be spread across available capacity. A load
balancer is the component that accepts client connections and decides which backend
should serve each one.

NetRoute is a Layer-4 TCP load balancer implemented in Java 21. It accepts real TCP
connections on port 7000, selects a healthy backend with Round Robin, Least
Connections or a weighted Adaptive algorithm, opens a second TCP connection to that
backend, and relays bytes in both directions until the connection ends. A background
health monitor performs real TCP connect checks and moves failed backends out of the
routing pool; recovered backends return automatically after a configurable number of
successful checks. A Spring Boot application on port 8080 exposes a REST API and a
dark, responsive dashboard that displays only values derived from real socket
activity: connections, bytes, messages, latency, health transitions and events.

The project deliberately avoids simulating traffic or fabricating metrics. Every
counter is incremented by an actual `accept()`, `read()`, `write()` or health-check
`connect()`. The final build contains 49 automated tests, including socket-level
integration tests, and the live system was exercised with concurrent clients, all
three algorithms, a real backend failure, a real restart and a graceful shutdown. The
result is a compact but complete demonstration of transport-layer load balancing,
concurrency, health monitoring, failover and observability.

---

## 1. Introduction

A load balancer sits between clients and a pool of servers. Clients connect to one
stable address; the load balancer chooses a backend for each connection. This provides
three practical benefits:

1. **Scalability** — traffic is distributed over several machines instead of
   overloading one.
2. **Availability** — if a backend fails, new connections can be sent to the remaining
   healthy backends.
3. **Maintainability** — a backend can be removed, restarted or upgraded while the
   service continues on the others.

Load balancers operate at different layers. A Layer-7 (application) load balancer
understands HTTP and can route by URL, header or cookie. A Layer-4 (transport) load
balancer forwards whole TCP connections without interpreting the payload. Layer 4 is
protocol-agnostic: it can carry HTTP, a custom text protocol, a binary protocol or
encrypted TLS traffic without modification.

NetRoute is a Layer-4 load balancer built for learning and demonstration. It uses
plain Java sockets for the data plane and Spring Boot only for configuration, the REST
API and the dashboard. The implementation is intentionally small enough to read and
explain, but it handles real connections, real failures and real concurrency rather
than a simulation.

---

## 2. Problem Statement

A service that runs on a single backend has two problems:

- **Capacity:** one process has a finite number of threads, connections and CPU
  cycles. As clients increase, response time grows and connections are refused.
- **Single point of failure:** if the process stops, every client fails until an
  administrator restarts it manually.

A simple solution is to run several identical backends behind one entry point.
However, a naive entry point creates new problems:

- How is a backend chosen, and is the choice fair?
- How does the entry point know that a backend has died?
- How does traffic avoid a dead backend without restarting the entry point?
- How does a recovered backend return to service?
- How can an operator see what is happening?
- How are threads, queues and memory kept bounded under overload?

Many production load balancers exist (hardware appliances, NGINX, HAProxy, cloud
services), but they are large, configuration-driven and opaque to a student. The
problem addressed by this project is to build a **small, correct, observable Layer-4
load balancer from first principles**, using real TCP sockets, with documented
algorithms, real health checks, automatic failover and recovery, and honest metrics.

---

## 3. Objectives

The project has the following objectives:

1. Implement a real TCP proxy using `ServerSocket`, `Socket` and blocking streams, not
   an HTTP-only simulation.
2. Support at least three load-balancing algorithms: Round Robin, Least Connections
   and a documented weighted Adaptive algorithm.
3. Allow backend weights to be configured and used by the Adaptive algorithm.
4. Perform real TCP health checks with configurable interval, timeout, failure
   threshold and recovery threshold.
5. Model backend states explicitly: `HEALTHY`, `UNHEALTHY`, `RECOVERING`, `DISABLED`.
6. Remove failed backends from routing automatically and return recovered backends
   without restarting NetRoute.
7. Provide connect-time failover when a backend dies between health checks.
8. Support at least three independently startable and stoppable demo backends.
9. Forward bytes bidirectionally over persistent connections and propagate TCP
   half-close correctly.
10. Collect real metrics and events and expose them through a REST API and a live
    dashboard.
11. Keep resources bounded with fixed thread pools, bounded queues, a hard connection
    cap and bounded history.
12. Shut down gracefully and release the listening ports.
13. Provide automated tests, Windows scripts and complete documentation.

---

## 4. Existing System

Several categories of load balancers are already available.

### 4.1 Hardware load balancers

Dedicated appliances from F5, Citrix and similar vendors provide very high throughput,
TLS offloading, advanced health checks and redundancy. They are expensive, require
specialist configuration and are not suitable for a small academic deployment.

### 4.2 Software load balancers

NGINX and HAProxy are mature software load balancers. NGINX is primarily an HTTP
server and reverse proxy with a Layer-4 `stream` module. HAProxy is a high-performance
TCP/HTTP proxy with extensive health-check and ACL features. Both are excellent
production tools, but their internals are large and not designed to be read as a
teaching example. Their configuration languages and feature sets obscure the basic
mechanics of accept, select, connect and relay.

### 4.3 Cloud load balancers

Cloud providers offer managed Layer-4 and Layer-7 load balancers. They remove
operational work but depend on a cloud account, add cost and hide the implementation.

### 4.4 DNS round robin

DNS can return several IP addresses for one name. This is simple and cheap, but DNS
has no health awareness, no connection-level state, no failover and long caching
delays. It is not a substitute for a real load balancer.

### 4.5 Client-side load balancing

Some libraries choose a backend inside the client. This requires every client to
implement the policy and to know the backend list, which is impractical for arbitrary
TCP clients.

### 4.6 Limitations relevant to this project

The existing systems are either too large to study, too expensive, cloud-dependent or
not truly connection-aware. None of them provides a small Java codebase where the
accept loop, selection policy, relay, health state machine and metrics can be
inspected and modified by a student. That gap motivates NetRoute.

---

## 5. Proposed System

NetRoute is a single Java process with two logical planes:

- **Data plane** — a TCP listener, a backend selector, a backend connector and a
  bidirectional relay. It uses plain blocking sockets and two relay tasks per
  connection.
- **Control and observability plane** — a health monitor, a backend registry, three
  selection strategies, a metrics collector, an event log, a REST API and a dashboard.

The proposed system has the following characteristics:

- Clients connect to one port (`7000`); they do not know which backend serves them.
- The backend is chosen per connection from the currently eligible set
  (`enabled && HEALTHY`).
- The algorithm can be changed at runtime without dropping existing connections.
- Health checks are real TCP connects, not simulated status flags.
- A backend that reaches the failure threshold is removed from the eligible set.
- A backend that reaches the recovery threshold returns to the eligible set.
- A connect-time retry handles the window between a real failure and health detection.
- The dashboard and REST API read the same in-memory state; no metric is invented for
  display.
- Thread pools, queues, connection count and history sizes are bounded.
- Windows `.bat` scripts start, stop, inspect, load-test and demonstrate the system.

---

## 6. Architecture

### 6.1 High-level diagram

```
                        TCP clients
                             |
                             |  localhost:7000
                             v
                 +-------------------------+
                 |        NetRoute         |
                 |                         |
                 |  TcpProxyServer         |
                 |    accept thread        |
                 |    client pool (setup)  |
                 |    relay pool (2/conn)  |
                 |                         |
                 |  AlgorithmManager       |
                 |    Round Robin          |
                 |    Least Connections    |
                 |    Adaptive             |
                 |                         |
                 |  BackendRegistry        |
                 |  HealthMonitor          |
                 |  MetricsCollector       |
                 |  ConnectionTracker      |
                 |  EventLog               |
                 +-----+-----------+-------+
                       |           |
          +------------+           +------------+
          |            |            |            |
          v            v            v            v
      Backend-A    Backend-B    Backend-C    (optional
       :9001        :9002        :9003       runtime backend)
```

The Spring Boot web server runs in the same JVM on port 8080 and serves the REST API
and the static dashboard. It does not carry proxied traffic.

### 6.2 Components

| Component | Responsibility |
|---|---|
| `TcpProxyServer` | Owns the listener, accept loop, thread pools, connection cap, connect-time failover and graceful shutdown. |
| `ProxyConnection` | One proxied connection: two relay tasks, half-close propagation, exactly-once finalization. |
| `MessageObserver` | Optional read-only counting of newline-delimited messages and RTT. Never changes bytes. |
| `BackendRegistry` | Thread-safe backend map with stable ordering, validation and add/remove/enable/disable. |
| `BackendServer` | Per-backend state machine, counters, latency statistics and health history. |
| `HealthMonitor` | Scheduled real TCP checks, parallel checks, thresholds and state transitions. |
| `AlgorithmManager` | Holds the active strategy and supports atomic runtime switching. |
| `MetricsCollector` | Global `LongAdder`/`AtomicInteger` counters for connections, bytes, messages and failures. |
| `ConnectionTracker` | Active connection records plus the 200 most recent completed records. |
| `EventLog` | Bounded 500-entry event history and structured SLF4J logging. |
| `NetRouteService` | Aggregates state for the API and performs controlled mutations. |
| REST controllers | Thin HTTP adapters with Bean Validation and safe error responses. |
| Dashboard | Static HTML/CSS/JS that polls the API every 2 seconds and renders charts and tables. |

### 6.3 Connection lifecycle

```
client connect
    |
    v
accept() -> configure socket (TCP_NODELAY, keepalive, SO_TIMEOUT)
    |
    v
reserve a connection slot atomically (hard cap)
    |
    v
client pool: create ConnectionRecord, recordAccepted()
    |
    v
registry.getEligible()  (enabled && HEALTHY, stable id order)
    |
    v
algorithm.select(eligible)
    |
    v
new Socket().connect(backend, connect-timeout)
    |  failure -> exclude backend, record error, retry up to 3 distinct backends
    v
record.setBackend(), record.markActive(), backend.recordConnectionOpened()
    |
    v
ProxyConnection.start(relay pool): two relay tasks
    |                               client -> backend
    |                               backend -> client
    v
EOF in one direction -> destination.shutdownOutput() (half-close)
    |
    v
both directions done (or error) -> finalize exactly once
    |
    v
backend.recordConnectionClosed(), metrics.recordCompleted(),
tracker.complete(), active map remove, event log entry
```

The **exactly-once finalization** is the most important correctness invariant. Every
accepted connection must decrement the active count, decrement the backend count, move
to the recent list and write one event exactly once. Double finalization corrupts
counters; missing finalization leaks capacity.

### 6.4 Threading model

| Pool / thread | Default count | Work | Rejection policy |
|---|---:|---|---|
| Accept thread | 1 | `accept()`, socket options, connection cap, submit to client pool | — |
| Client setup pool | 100 | Select backend, TCP connect, create `ProxyConnection` | `AbortPolicy`; client receives a rejection message |
| Relay pool | 400 | Two blocking relay tasks per connection | `AbortPolicy`; connection is closed and finalized |
| Health scheduler | 1 | Tick every 3 s with fixed delay | — |
| Health workers | 4 | Parallel real TCP checks | Bounded queue; extra checks wait |
| Tomcat | Spring default | Dashboard and REST API | — |

A blocking `InputStream.read()` cannot wait for both directions at once. Two relay
tasks per connection let each direction block independently. A connection therefore
uses two relay threads for its lifetime, which is why the configuration enforces:

```
relay-threads >= 2 * max-concurrent-connections
```

With defaults, `400 >= 2 * 200`. The client pool only handles setup, so it can be
smaller than the relay pool.

All counters use `LongAdder` or `AtomicInteger`/`AtomicLong`; the registry uses
`ConcurrentHashMap`; mutable backend state and latency statistics are guarded by small
synchronized blocks. No lock is held during socket I/O.

### 6.5 Startup and shutdown

Startup order:

1. Spring binds and validates `netroute.*` configuration.
2. The registry loads the configured backends. Startup backends begin optimistically
   `HEALTHY` (or `DISABLED` if configured disabled) so the first client is not
   rejected while waiting for a health tick.
3. `TcpProxyServer` starts: creates both pools, binds the listener and starts the
   accept thread.
4. `HealthMonitor` starts: one scheduler and four workers; the first check runs
   immediately.
5. Tomcat serves the dashboard and API on port 8080.

Shutdown runs in reverse order: health monitor, then proxy, then Spring/Tomcat. The
proxy stops accepting, waits up to `shutdown-grace-ms` for active connections, closes
the rest, shuts down both pools and releases the listener. The stop script uses the
loopback-only `POST /api/admin/shutdown` endpoint so a hidden-window JVM still drains
gracefully.

---

## 7. Technologies Used

| Technology | Version / role | Why it was chosen |
|---|---|---|
| Java | 21 | Modern LTS, familiar concurrency utilities, strong socket API. |
| Spring Boot | 3.5.16 | Configuration binding, dependency injection, embedded web server and REST API. |
| Maven Wrapper | 3.9.16 | Reproducible build without requiring a separate Maven installation. |
| JUnit 5 | Spring Boot test starter | Unit and integration tests, including real sockets. |
| `java.net` sockets | JDK | Real TCP listener, client sockets and blocking streams. |
| `ExecutorService` / `ScheduledExecutorService` | JDK | Bounded thread pools and periodic health checks. |
| `ConcurrentHashMap`, `LongAdder`, `AtomicInteger` | JDK | Thread-safe state without coarse locking. |
| SLF4J / Logback | Spring Boot default | Structured server-side logging. |
| Chart.js | Bundled locally | Dashboard charts without a CDN dependency. |
| HTML/CSS/JavaScript | Static assets | Responsive dark dashboard. |
| PowerShell + `.bat` | Windows | Start, stop, status, load test and failover scripts. |

No database, message broker, container or cloud service is required. The application
runs as a single JVM on a laptop.

---

## 8. TCP Communication

### 8.1 The three-way handshake

TCP establishes a connection with three segments:

1. Client sends `SYN(seq=x)`.
2. Server replies `SYN+ACK(seq=y, ack=x+1)`.
3. Client sends `ACK(ack=y+1)`.

After this handshake, both sides may send data. A successful `Socket.connect()` means
the handshake completed and the server's listen backlog accepted the connection. It
does not prove that the application behind the port is functioning correctly.

### 8.2 Two connections per proxied client connection

For every client connection, NetRoute creates **two** TCP connections:

```
client  <---- TCP connection 1 ---->  NetRoute  <---- TCP connection 2 ---->  backend
```

NetRoute terminates both connections and copies bytes between them. It is a spliced
endpoint, not a packet forwarder. This is why it can inspect connection-level state
(active counts, bytes, duration) even though it does not parse the payload.

### 8.3 Bidirectional relay and half-close

Each direction runs in its own task:

- `client -> backend`: read from the client socket, write to the backend socket.
- `backend -> client`: read from the backend socket, write to the client socket.

When one direction reaches EOF, NetRoute calls `shutdownOutput()` on the destination
socket instead of closing both sockets immediately. This propagates a TCP **half-close**:
the peer learns that no more data will arrive in that direction, but the other
direction can still carry a response. The connection is finalized only after both
directions finish (or an error occurs).

The relay uses an 8192-byte buffer and writes exactly the bytes read. The optional
`MessageObserver` counts newline bytes for the demo protocol, but the forwarded byte
stream is unchanged.

### 8.4 Socket options

| Option | Purpose |
|---|---|
| `TCP_NODELAY` | Disables Nagle batching so small request/response messages are sent immediately. |
| `SO_KEEPALIVE` | Lets the operating system detect a dead peer on an idle connection. |
| `SO_TIMEOUT` | Bounds a blocking read; the default client idle timeout is 120 s. |
| `SO_REUSEADDR` | Allows the listener to bind a port still in `TIME_WAIT` after a restart. |
| Connect timeout | Bounds `Socket.connect()` to a backend (default 2 s). |

### 8.5 Backpressure, timeouts and TIME_WAIT

- **Backpressure** occurs when a writer is faster than the receiver's socket buffer.
  A blocking `write()` then blocks the relay task, which naturally slows the reader.
  This is desirable: it prevents unbounded memory growth.
- **Timeouts** prevent a dead or idle peer from holding a relay thread forever.
- **`TIME_WAIT`** is a normal TCP state after the side that closes first waits for
  late segments. It is not a thread or memory leak. `SO_REUSEADDR` lets a restarted
  listener bind the port while old connections finish.

---

## 9. Load-Balancing Algorithms

All strategies receive the same input: the **eligible** backends
(`enabled == true` and `state == HEALTHY`), sorted by backend id for deterministic
behaviour. A strategy returns one backend, or `null` when the list is empty. Each new
connection reads the current algorithm once; existing connections are not migrated.

### 9.1 Round Robin

Assign connections cyclically:

```
index = floorMod(counter.getAndIncrement(), candidates.size())
return candidates.get(index)
```

Properties:

- Simple and predictable.
- Even distribution when backends are homogeneous.
- Ignores current load and latency.
- A slow backend still receives its full share.

With three healthy backends, 90 connections produce exactly 30 per backend and the
cycle `A → B → C` repeats. If one backend becomes unhealthy, the eligible list shrinks
to two and the same counter wraps modulo two; no reset is required.

### 9.2 Least Connections

Choose the backend with the fewest active proxied connections:

```
minimum = min(activeConnections)
tied = candidates with active == minimum
index = floorMod(tieBreaker.getAndIncrement(), tied.size())
return tied.get(index)
```

Properties:

- Reacts to current connection load.
- Works well for long-lived sessions.
- Assumes connection count is a reasonable proxy for work.
- One idle connection counts the same as one busy connection.
- Ties rotate so equal backends are used alternately.

### 9.3 Adaptive (default)

Score every eligible backend and choose the lowest score:

```
score = connectionWeight × (activeConnections ÷ weight)
      + latencyWeight    × (effectiveLatencyMs ÷ latencyBaselineMs)
      + (state == HEALTHY ? 0 : healthPenalty)
```

Default parameters:

| Parameter | Default | Meaning |
|---|---:|---|
| `connection-weight` | 1.0 | How much current load matters. |
| `latency-weight` | 1.0 | How much latency matters. |
| `latency-baseline-ms` | 10.0 | Latency that contributes one score unit. |
| `health-penalty` | 100.0 | Defensive penalty for a non-healthy backend. |
| EWMA alpha | 0.2 (code) | Weight of the newest RTT sample. |

`effectiveLatencyMs` uses, in order:

1. The recent request/response RTT EWMA, if message samples exist:
   `recent = 0.2 × sample + 0.8 × recent`.
2. The latest TCP health-check latency if no request samples exist.
3. Zero, which the strategy treats as “unmeasured” and replaces with the baseline so
   the latency term is `latencyWeight × 1.0` rather than zero. An unmeasured backend is
   therefore not artificially favoured.

Scores within `1e-9` are tied; a rotating counter chooses among tied backends so they
are used evenly.

**Worked example.** With `cw=1`, `lw=1`, baseline 10 ms:

| Backend | Weight | Active | Recent RTT | Score |
|---|---:|---:|---:|---:|
| A | 1 | 4 | 6 ms | 4.6 |
| B | 2 | 6 | 12 ms | 4.2 |
| C | 1 | 1 | 18 ms | 2.8 |

C wins despite being the slowest because it has far fewer active connections. B beats
A because its weight of 2 halves its load term.

### 9.4 Comparison

| Criterion | Round Robin | Least Connections | Adaptive |
|---|---|---|---|
| Uses active connections | no | yes | yes |
| Uses latency | no | no | yes |
| Uses backend weight | no | no | yes |
| Reacts to a slow backend | no | indirectly | yes |
| Predictable cycle | yes | no | no |
| Tuning required | none | none | weights and baseline |
| Default | no | no | **yes** |

### 9.5 Measured algorithm results

These results were produced against the running system with real TCP connections.

| Algorithm | Test configuration | Actual distribution | Limitation |
|---|---|---|---|
| Round Robin | 90 sequential `INFO` connections, 3 healthy backends | **A=30, B=30, C=30**; spread 0; exact `A → B → C` cycle | Even only while the eligible set is stable. |
| Least Connections | 6 persistent connections; close 2 on A; open 2 more | Held **2/2/2**; after close **A=0, B=2, C=2**; next two both went to **A**; final **2/2/2**; all closed **0/0/0** | Counts connections, not requests; short-lived connections may all see zero. |
| Adaptive | Temporary Backend-D with real 120 ms delay; one Round Robin warm-up; 60 Adaptive connections | D EWMA **264.15 ms**; **A=1, B=1, C=58, D=0**; scores C **0.110**, D **26.415** | EWMA is protocol-specific; sequential connections make latency dominate; a persistently slow backend can be starved. |

The Adaptive result is the clearest evidence that the algorithm uses real
measurements: the slow backend received zero connections, while the lowest-scoring
backend received 58 of 60.

---

## 10. Health Monitoring

### 10.1 Check mechanism

Every health check opens a real TCP connection to the backend's host and port with a
configurable timeout (default 1000 ms). A successful three-way handshake counts as a
success; the socket is closed immediately. A refused or timed-out connect counts as a
failure. Checks for all non-disabled backends run in parallel on a four-thread worker
pool, scheduled every 3000 ms with `scheduleWithFixedDelay` so ticks never overlap.

An in-flight guard ensures that a scheduled tick and an immediate `checkNow()` cannot
check the same backend concurrently and advance the failure or recovery streak twice.

### 10.2 States

| State | Eligible for new connections? | Meaning |
|---|---|---|
| `HEALTHY` | yes | Checks are passing; receives new connections. |
| `UNHEALTHY` | no | Failure threshold reached; removed from routing. |
| `RECOVERING` | no | Responding again but has not reached the recovery threshold. |
| `DISABLED` | no | Administratively disabled; checks are skipped. |

Transitions:

```
                 failure threshold reached
   HEALTHY  ----------------------------------->  UNHEALTHY
      ^                                             |
      |                                             | first successful check
      | recovery threshold reached                  v
      +----------------------------------------  RECOVERING
                                                    |
                                                    | any failed check
                                                    v
                                                UNHEALTHY

   any state --(admin disable)--> DISABLED --(admin enable)--> RECOVERING
```

### 10.3 Thresholds and timing

| Setting | Default | Effect |
|---|---:|---|
| Interval | 3000 ms | Time between health-check ticks. |
| Timeout | 1000 ms | Maximum connect time for one check. |
| Failure threshold | 3 | Consecutive failures required for `UNHEALTHY`. |
| Recovery threshold | 2 | Consecutive successes required for `HEALTHY`. |

With defaults, detection takes roughly three intervals plus the failed connect time:
about 6–9 seconds in practice. In the live test, Backend-B was marked `UNHEALTHY`
**7.77 s** after it was stopped (event-based measurement in an earlier run: 6.84 s).
Recovery takes roughly two intervals; the live test measured 3.01 s from
`BACKEND_RECOVERING` to `BACKEND_RECOVERED`, and 9.50 s from the restart command when
the demo recompile time is included.

### 10.4 Optimistic startup

Startup backends begin `HEALTHY` so the first client does not wait for a check tick.
This is a deliberate trade-off: a dead startup backend may receive one failed connect
attempt before the first checks remove it. The connect-time failover path covers that
window. Backends added at runtime or re-enabled begin `RECOVERING` and require the
recovery threshold before receiving traffic.

### 10.5 What a TCP check proves

A successful TCP connect proves that the host is reachable, the port is listening and
the accept path works. It does **not** prove that the application can process a
request correctly. A backend that accepts connections but returns errors is still
considered healthy at Layer 4. This is a documented limitation, not a defect.

---

## 11. Failover and Recovery

NetRoute has two complementary failover mechanisms.

### 11.1 Health-based failover

The health monitor removes a backend from the eligible set when it reaches the failure
threshold. New connections are then routed to the remaining healthy backends. This is
the primary automatic failover path. It is recorded as a `BACKEND_FAILED` event and
increments `backendFailureCount` once per outage.

### 11.2 Connect-time failover

Health checks are periodic, so a backend can die between checks. If the first
`Socket.connect()` to the selected backend fails, `connectWithFailover`:

1. excludes that backend id,
2. records the connection failure and a global error,
3. selects again from the remaining eligible backends,
4. repeats for up to **3 distinct backends**.

If no backend can be reached, the client receives
`NETROUTE: no healthy backend available\n` and the connection is closed. The proxy
itself stays alive and keeps accepting new clients. Each retry after the first
increments `failoverCount`.

### 11.3 Metric definitions

The three failure-related metrics are intentionally separate and are never summed:

| Metric | Definition | Unit |
|---|---|---|
| `backendFailureCount` | One health transition to `UNHEALTHY` (`BACKEND_FAILED`) | One per outage |
| `failoverCount` | One client connection whose first backend refused the connect and was retried on another | One per connection |
| `failedConnections` | One client that could not be served at all (no healthy backend, setup failure or rejection) | One per client |

This distinction matters. In the live outage test, Backend-B was removed from the pool
before any client tried it, so no connect-time retry occurred and `failoverCount`
remained 0. The outage was still a real failover and was counted by
`backendFailureCount=1` and recorded as `BACKEND_FAILED`. The dashboard labels the
backend-failure KPI explicitly and shows connection failovers as a separate subtext.

### 11.4 Measured failure and recovery timeline

| Measurement | Actual result |
|---|---|
| Backend-B stopped | 12:26:07.145 |
| First failed check | 12:26:08.431 (`failure 1/3`) |
| `BACKEND_FAILED` event | 12:26:14.516 |
| Observed detection time | **7.77 s** (event-based 6.84 s in the earlier run) |
| State after detection | `UNHEALTHY`, 3 consecutive failures |
| `backendFailureCount` | **1** |
| `failoverCount` | 0 (no client attempted the removed backend) |
| 50 connections during outage | **50/50 success**, A=0, **B=0**, C=50 |
| 10 Round Robin proof connections | A=5, **B=0**, C=5 |
| Client failures during outage | **0** |
| Restart command | 12:26:29.529 |
| `BACKEND_RECOVERING` | 12:26:35.674 (1/2 successes) |
| `BACKEND_RECOVERED` | 12:26:38.705 |
| Time to `HEALTHY` | **9.50 s** from the restart command (includes recompile) |
| 50 connections after recovery | **50/50 success**, A=17, B=17, C=16 |

Representative log lines:

```
12:26:14.516 WARN  NETROUTE.EVENT - type=BACKEND_FAILED backend=backend-b
message=Backend Backend-B marked UNHEALTHY: Failed 3 consecutive health checks:
ConnectException: Connection refused: getsockopt

12:26:35.674 INFO  NETROUTE.EVENT - type=BACKEND_RECOVERING backend=backend-b
message=Backend Backend-B is responding again (1/2 successful checks)

12:26:38.705 INFO  NETROUTE.EVENT - type=BACKEND_RECOVERED backend=backend-b
message=Backend Backend-B recovered and returned to the routing pool
```

### 11.5 Recovery and stale latency

An earlier version kept the pre-failure EWMA latency after recovery. With Adaptive, a
recovered backend could score worse than its peers and never receive traffic, so it
could never refresh its sample — permanent starvation. The fix:

- discard the recent latency EWMA when a backend becomes `UNHEALTHY` or `DISABLED`;
- treat the first post-recovery sample as the new EWMA instead of diluting it with 0;
- keep cumulative min/max/average history;
- floor health-check latency at 1 ms so sub-millisecond loopback connects remain a
  positive sample.

A unit test covers this behaviour, and the live demo shows traffic returning to the
recovered backend.

---

## 12. Implementation

### 12.1 Package structure

| Package | Contents |
|---|---|
| `com.netroute` | Spring Boot entry point. |
| `com.netroute.proxy` | Listener, accept loop, relay, message observer. |
| `com.netroute.health` | Scheduled health checks and transitions. |
| `com.netroute.model` | Backend state machine, state enum and records. |
| `com.netroute.backend` | Thread-safe registry and validation. |
| `com.netroute.balancing` | Round Robin, Least Connections, Adaptive and the manager. |
| `com.netroute.metrics` | Global counters and connection tracking. |
| `com.netroute.events` | Event types, severity and bounded event log. |
| `com.netroute.api` | REST controllers, DTOs and exception handling. |
| `com.netroute.service` | Aggregation facade. |
| `com.netroute.config` | Typed configuration and validation. |
| `com.netroute.loadtest` | Java load-testing client. |

### 12.2 Configuration

Defaults live in `src/main/resources/application.yml`. An optional
`config/netroute.yml` can override them.

| Key | Default | Meaning |
|---|---:|---|
| `netroute.proxy.port` | 7000 | TCP listener port (`0` = ephemeral). |
| `netroute.proxy.connect-timeout-ms` | 2000 | Backend connect timeout. |
| `netroute.proxy.client-idle-timeout-ms` | 120000 | Socket read timeout; 0 disables. |
| `netroute.proxy.client-threads` | 100 | Connection-setup pool. |
| `netroute.proxy.client-queue-capacity` | 300 | Setup queue bound. |
| `netroute.proxy.relay-threads` | 400 | Relay pool (2 tasks per connection). |
| `netroute.proxy.relay-queue-capacity` | 2000 | Relay queue bound. |
| `netroute.proxy.max-concurrent-connections` | 200 | Hard connection cap. |
| `netroute.proxy.shutdown-grace-ms` | 5000 | Grace period for open connections. |
| `netroute.proxy.buffer-size` | 8192 | Relay buffer bytes. |
| `netroute.proxy.message-tracking-enabled` | true | Count lines and RTT for the demo protocol. |
| `netroute.health.interval-ms` | 3000 | Time between health-check ticks. |
| `netroute.health.timeout-ms` | 1000 | TCP connect timeout for checks. |
| `netroute.health.failure-threshold` | 3 | Consecutive failures to `UNHEALTHY`. |
| `netroute.health.recovery-threshold` | 2 | Consecutive successes to `HEALTHY`. |
| `netroute.health.threads` | 4 | Parallel check workers. |
| `netroute.health.history-size` | 120 | Samples kept per backend. |
| `netroute.balancing.algorithm` | ADAPTIVE | `ROUND_ROBIN`, `LEAST_CONNECTIONS`, `ADAPTIVE`. |
| `netroute.balancing.adaptive.connection-weight` | 1.0 | Load term weight. |
| `netroute.balancing.adaptive.latency-weight` | 1.0 | Latency term weight. |
| `netroute.balancing.adaptive.latency-baseline-ms` | 10.0 | Latency normalizer. |
| `netroute.balancing.adaptive.health-penalty` | 100.0 | Defensive penalty for non-healthy. |
| `netroute.backends[]` | A/B/C on 9001–9003 | Startup backend definitions. |

Validation rejects invalid ports, thresholds, algorithms and backend definitions, and
enforces `relay-threads >= 2 × max-concurrent-connections` at startup.

### 12.3 REST API

| Method | Path | Description |
|---|---|---|
| `GET` | `/api/overview` | System status, ports, totals, uptime, thresholds. |
| `GET` | `/api/backends` | All backends with state and metrics. |
| `GET` | `/api/backends/{id}` | One backend. |
| `POST` | `/api/backends` | Register a backend. |
| `DELETE` | `/api/backends/{id}` | Remove a backend. |
| `PUT` | `/api/backends/{id}/enable` | Enable; enters `RECOVERING`. |
| `PUT` | `/api/backends/{id}/disable` | Disable and remove from routing. |
| `GET` | `/api/algorithm` | Current algorithm and adaptive weights. |
| `PUT` | `/api/algorithm` | Switch algorithm. |
| `GET` | `/api/metrics` | Traffic, connections, backends and latency. |
| `GET` | `/api/health` | Health summary and per-backend state. |
| `GET` | `/api/health/history` | Per-backend health-check samples. |
| `GET` | `/api/events` | Newest events first. |
| `POST` | `/api/admin/shutdown` | Graceful shutdown; loopback callers only. |

Errors are returned as `{timestampEpochMs, status, error, message, path}` with no stack
traces. The shutdown endpoint is loopback-only and is not a remote administration API.

### 12.4 Dashboard

The dashboard is a static HTML/CSS/JavaScript page served by Spring Boot. It polls the
REST API every 2 seconds and renders:

- KPI cards: port, uptime, total/active/failed connections, backend failures and
  connection failovers.
- Backend cards: state, active/total connections, RTT, checks, availability, uptime.
- A traffic doughnut chart and a health-check latency line chart (Chart.js bundled
  locally, no CDN).
- A live connection table (active first, then recent).
- Health monitoring table and event log.
- Algorithm selector and add/enable/disable/remove backend controls.

All API strings are rendered through an HTML-escaping helper. The layout is responsive
and uses a dark theme.

### 12.5 Demo protocol

The demo backends speak newline-delimited UTF-8 text. One request line produces one
response line.

| Command | Response | Purpose |
|---|---|---|
| `PING` | `PONG <name>` | Liveness and latency. |
| `INFO` | `INFO name=... port=... connections=... requests=... active=... uptime=...` | Identify the backend. |
| `ECHO <text>` | `ECHO <text>` | Payload round trip. |
| `DELAY <ms>` | `DELAY <ms> name=<name>` | Simulate a slow backend. |
| `STATUS` | `STATUS name=... state=RUNNING active=... requests=...` | Backend self-report. |
| `QUIT` | `BYE name=<name>` | Close cleanly. |
| `CRASH` | `CRASHING name=<name>` | Kill the backend process for a demo. |

The proxy does not parse or rewrite these messages. The optional observer only counts
`\n` bytes to report message counts and RTT; forwarding is byte-for-byte. Disable
observation with `netroute.proxy.message-tracking-enabled=false` for arbitrary binary
traffic.

### 12.6 Windows scripts

| Script | Purpose |
|---|---|
| `scripts\build.bat` | Run all tests and build `target\netroute.jar`. |
| `scripts\start-backends.bat` | Compile and start Backend-A/B/C on 9001–9003. |
| `scripts\start-netroute.bat` | Start NetRoute and wait for the dashboard. |
| `scripts\status.bat` | Print a compact live status report. |
| `scripts\test-load.bat` | Run the Java load-testing client. |
| `scripts\demo-failover.bat` | Stop Backend-B, verify avoidance, restart and verify recovery. |
| `scripts\stop-netroute.bat` | Graceful shutdown and port-release check. |
| `scripts\stop-backends.bat` | Stop the three demo backends. |

The `.bat` files are thin wrappers around PowerShell `.ps1` files. The wrappers use
`-ExecutionPolicy Bypass` so they work without changing the machine's execution
policy.

---

## 13. Testing and Results

### 13.1 Test environment

| Item | Value |
|---|---|
| Operating system | Windows 11 |
| JDK | 21.0.13.1 |
| Maven | 3.9.16 (wrapper) |
| Spring Boot | 3.5.16 |
| Test date | 2026-11-28 |
| Network | localhost (loopback) |
| Backends | three Java demo processes on 9001–9003 |

### 13.2 Automated tests

```
[INFO] Tests run: 49, Failures: 0, Errors: 0, Skipped: 0
[INFO] Building jar: ...\target\netroute.jar
[INFO] BUILD SUCCESS
```

| Test class | Tests | Focus |
|---|---:|---|
| `RoundRobinStrategyTest` | 4 | Cyclic order, empty list, shrinking list, 300 concurrent selections split 100/100/100. |
| `LeastConnectionsStrategyTest` | 4 | Minimum active count, rotating tie-break, eligible-list discipline, non-negative counters. |
| `AdaptiveStrategyTest` | 5 | Lower latency wins, higher weight wins, exact documented score, health penalty, neutral unmeasured latency. |
| `BackendServerTest` | 10 | Failure/recovery thresholds, interrupted recovery, disabled behaviour, counters, latency statistics, stale-latency reset, bounded history, uptime. |
| `BackendRegistryTest` | 7 | Add/order, duplicate ids, invalid definitions, eligibility, remove/not-found, startup config, duplicate config fail-fast. |
| `ConfigurationValidationTest` | 5 | Defaults, invalid ports/thresholds/algorithm, relay-capacity invariant, backend validation. |
| `TcpProxyIntegrationTest` | 9 | Real forwarding, Round Robin, Least Connections, failure + recovery, all backends down, 40 concurrent clients, connect-time failover accounting, hard connection cap, graceful shutdown/port release. |
| `ApiIntegrationTest` | 5 | Live overview/dashboard/metrics, algorithm read/change, backend lifecycle, invalid input, health/history/events. |

The socket tests use ephemeral ports, so they do not conflict with the demo instances.
The full-application test starts a real Spring context and waits for real health
transitions.

### 13.3 Final test summary

| Area | Configuration | Actual result |
|---|---|---|
| TCP forwarding | Persistent connection: `INFO`, `DELAY 120`, `ECHO`, three `PING`, `QUIT`; client half-close | All responses correct; delay observed at 175 ms; response after client `FIN`; clean EOF. |
| Concurrency | 40 clients × 3 messages; live 30 × 300 × 3 and 20 × 120 × 3 | 0 failures; 900/900 and 360/360 responses; active returned to 0. |
| Round Robin | 90 sequential connections, 3 healthy | **A=30, B=30, C=30**; spread 0; exact cycle. |
| Least Connections | 6 held connections; close 2 on A; open 2 | **2/2/2**; after close **A=0, B=2, C=2**; next two to **A**; final **2/2/2**; all closed 0/0/0. |
| Adaptive | Temporary 120 ms backend; one warm-up cycle; 60 connections | D EWMA **264.15 ms**; **A=1, B=1, C=58, D=0**; scores C 0.110, D 26.415. |
| Backend failure detection | Stop Backend-B; 3 failures at 3 s interval | `UNHEALTHY` in **7.77 s**; `backendFailureCount=1`; B removed. |
| Failover | 50 connections during outage; 10 Round Robin proof | **50/50** and **10/10** success; **B=0**; 0 failed clients. |
| Recovery | Restart B; recovery threshold 2 | `RECOVERING` → `RECOVERED` in **3.01 s**; `HEALTHY` **9.50 s** after command; post-recovery **50/50**, A=17/B=17/C=16. |
| Dashboard/API | Live browser and REST; API integration test | DOM matched REST; “Backend failures 2”, “0 connection failovers”, “Failed connections 0”; no console errors; 200/201/204/400/404. |
| Graceful shutdown | `scripts\stop-netroute.bat` | Graceful stop; ports 7000/8080 free; test rebinds the port and finds no pool threads. |

### 13.4 Live load test

A representative load test with 20 client threads, 120 connections and 3 messages per
connection produced:

```
Connections attempted:   120
Successful connections:  120
Failed connections:      0
Requests sent:           360
Responses received:      360
```

An earlier 30 × 300 × 3 run produced 300/300 successful connections and 900/900
responses. Counters reconciled: `total = successful + failed`, `active` returned to
zero, and per-backend totals summed to the global total.

### 13.5 Final state after the tests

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

Per-backend totals: **A=53, B=51, C=157** (sum 261). The missing one is the single
connection served by the temporary Backend-D before it was removed; global total
262 = 261 + 1. The second backend failure was Backend-D’s real health transition while
it was starting, followed by recovery. No value was adjusted by hand. Counters are
in-memory and reset when NetRoute restarts; this table records the completed test
session.

### 13.6 Limitations of the testing

- Tests run on localhost, so they do not measure WAN latency, packet loss or firewall
  behaviour.
- The demo protocol is newline-delimited text; message counts and RTT are not
  meaningful for arbitrary binary protocols unless observation is disabled.
- Load tests are short and run on a shared laptop; they demonstrate correctness under
  concurrency, not peak throughput.
- Health checks are TCP-level and do not detect application-level errors.
- The system was not tested under a real distributed denial-of-service load or with
  TLS termination.

---

## 14. Screenshots

Capture the images listed in `docs/screenshots/README.md` and insert them at the
matching placeholders below. Do not edit the values in the screenshots.

**Figure 14.1 — Dashboard overview**
<!-- Replace with: docs/screenshots/01-dashboard.png -->
_Capture: the full dashboard after startup with 3/3 healthy backends._

**Figure 14.2 — Backend cards and live metrics**
<!-- Replace with: docs/screenshots/02-backends.png -->
_Capture: backend states, active/total connections and RTT after a load test._

**Figure 14.3 — Round Robin distribution**
<!-- Replace with: docs/screenshots/03-round-robin.png -->
_Capture: the traffic chart after 90 Round Robin connections (30/30/30)._

**Figure 14.4 — Least Connections with held connections**
<!-- Replace with: docs/screenshots/04-least-connections.png -->
_Capture: active counts while six connections are held open._

**Figure 14.5 — Adaptive latency response**
<!-- Replace with: docs/screenshots/05-adaptive.png -->
_Capture: the latency chart and distribution with the slow backend avoided._

**Figure 14.6 — Backend failure**
<!-- Replace with: docs/screenshots/06-failure.png -->
_Capture: Backend-B `UNHEALTHY`, the `BACKEND_FAILED` event and the backend-failure KPI._

**Figure 14.7 — Automatic recovery**
<!-- Replace with: docs/screenshots/07-recovery.png -->
_Capture: Backend-B `HEALTHY` again and the `BACKEND_RECOVERED` event._

**Figure 14.8 — Load test output**
<!-- Replace with: docs/screenshots/08-load-test.png -->
_Capture: `scripts\test-load.bat` output with 0 failures._

**Figure 14.9 — Status output**
<!-- Replace with: docs/screenshots/09-status.png -->
_Capture: `scripts\status.bat` output showing RUNNING and 3/3 healthy._

**Figure 14.10 — Graceful shutdown**
<!-- Replace with: docs/screenshots/10-shutdown.png -->
_Capture: `scripts\stop-netroute.bat` output and the free-port confirmation._

---

## 15. Limitations

1. **Layer 4 only.** NetRoute routes whole TCP connections. It cannot route by URL,
   header, cookie or HTTP method, and it does not terminate TLS.
2. **TCP-level health checks.** A backend that accepts connections but returns
   application errors is still considered healthy.
3. **Connection-level balancing.** Least Connections and Adaptive count connections,
   not requests. A single long-lived connection can carry an arbitrary amount of work.
4. **No session affinity.** Two connections from the same client may go to different
   backends.
5. **In-memory state.** Backend configuration, counters and events reset on restart.
   There is no database and no shared state between instances.
6. **Single instance.** Running two NetRoute instances would require an external
   traffic distributor and shared health/metrics state.
7. **Platform threads.** Two relay threads per connection limit the number of
   concurrent connections on a small machine. Virtual threads are a possible
   extension.
8. **No authentication or TLS on the management API.** The dashboard/API should run on
   a trusted network or behind a reverse proxy.
9. **EWMA alpha is a constant.** It is 0.2 in code rather than configurable.
10. **No weighted Round Robin or least-response-time algorithm.** Weight is used only
    by Adaptive.
11. **No slow-start.** A recovered backend immediately receives its algorithm's share.
12. **Demo protocol assumption.** Message counts and RTT assume newline-delimited,
    in-order traffic. Disable observation for binary protocols.

---

## 16. Future Scope

1. **HTTP-aware health checks.** Add a pluggable check that sends `GET /health` and
   requires a 2xx response, while keeping TCP as the default.
2. **Consistent hashing.** Provide session affinity for caches and stateful services.
3. **Weighted Round Robin and weighted Least Connections.** Expose weight in more
   algorithms.
4. **TLS termination and passthrough.** Support both encrypted termination and raw
   TCP passthrough.
5. **Authentication and role-based access** for the management API.
6. **Persistent configuration and metrics.** Store backend definitions and export
   metrics to Prometheus or another time-series system.
7. **Virtual threads.** Replace the fixed relay pool with Java 21 virtual threads and
   re-evaluate the connection cap.
8. **Container and Kubernetes deployment.** Package as a container and use readiness
   and liveness probes.
9. **Circuit breaking and outlier ejection.** Remove a backend that returns
   application errors, not only one that refuses TCP connections.
10. **Rate limiting and connection quotas** per client or per backend.
11. **Horizontal scaling.** Run multiple NetRoute instances behind a VIP or DNS and
    share health state.
12. **Configurable EWMA and slow-start.** Tune responsiveness and ramp recovered
    backends gradually.

---

## 17. Conclusion

NetRoute demonstrates that the core ideas of load balancing can be implemented
clearly with plain Java sockets. The project accepts real TCP connections, selects a
backend with one of three documented algorithms, relays bytes bidirectionally with
half-close support, monitors backend health with real TCP checks, removes failed
backends automatically, returns recovered backends to the pool, and exposes honest
live metrics through a REST API and dashboard.

The final system passed 49 automated tests, including real-socket integration tests,
and was exercised live with concurrent clients, all three algorithms, a real backend
failure and restart, and a graceful shutdown. The measured results — 30/30/30 for
Round Robin, 2/2/2 for Least Connections, 58/60 to the lowest-latency backend for
Adaptive, 50/50 successful connections during an outage, and automatic recovery —
match the documented design.

The main value of the project is not that it replaces NGINX or HAProxy. It is that
every important mechanism is visible, testable and explainable: the accept loop, the
selection policy, the relay, the health state machine, the failover paths and the
counters. That makes it a useful teaching artifact and a solid foundation for the
extensions listed in the previous section.

---

## References

1. J. F. Kurose and K. W. Ross, *Computer Networking: A Top-Down Approach*, 8th ed.,
   Pearson, 2021.
2. W. R. Stevens, *TCP/IP Illustrated, Volume 1: The Protocols*, 2nd ed.,
   Addison-Wesley, 2011.
3. J. Postel, *Transmission Control Protocol*, RFC 793, IETF, 1981.
4. W. Eddy, *Transmission Control Protocol (TCP)*, RFC 9293, IETF, 2022.
5. Oracle, *Java SE 21 API Specification: `java.net.Socket`, `java.net.ServerSocket`,
   `java.util.concurrent`*, 2023.
6. Spring Boot Reference Documentation, version 3.5.x.
7. NGINX Documentation, *TCP and UDP Load Balancing*.
8. HAProxy Documentation, *Configuration Manual*.
9. Chart.js Documentation, version 4.x.

---

## Appendix A — Quick Commands

```bat
scripts\build.bat
scripts\start-backends.bat
scripts\start-netroute.bat
scripts\status.bat
scripts\test-load.bat --clients 20 --connections 120 --messages 3
scripts\demo-failover.bat
scripts\stop-netroute.bat
scripts\stop-backends.bat
```

## Appendix B — Metric Definitions

| Metric | Definition |
|---|---|
| `totalConnections` | Every accepted client socket, including rejected ones. |
| `activeConnections` | Accepted minus completed. |
| `successfulConnections` | A backend TCP connection was established. |
| `failedConnections` | The client could not be served at all. |
| `rejectedConnections` | Rejected by the connection cap or a pool rejection policy. |
| `completedConnections` | Connections that finished and were finalized. |
| `failoverCount` | Client connections retried after a refused connect. |
| `backendFailureCount` | Health transitions to `UNHEALTHY`, one per outage. |
| `errorCount` | Connection setup or relay errors recorded by the proxy. |
| `clientMessages` / `backendMessages` | Newline-delimited messages observed in each direction. |
| `bytesToBackend` / `bytesToClient` | Bytes actually relayed. |

Invariant: `totalConnections = successfulConnections + failedConnections`.
