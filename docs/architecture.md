# NetRoute Architecture

## 1. Purpose and scope

NetRoute is a transport-layer (Layer 4) TCP load balancer. It does not terminate
HTTP, parse headers, or rewrite payloads. Its job is to:

1. Accept client TCP connections on a single virtual port.
2. Choose an eligible backend according to the active algorithm.
3. Open a real TCP connection to that backend.
4. Copy bytes in both directions until both directions finish.
5. Track live state, metrics and events and expose them through a REST API and a
   dashboard.
6. Detect backend failures with periodic TCP checks and route around them, then
   return recovered backends to the pool automatically.

Spring Boot is used **only** for configuration binding, the embedded web server,
dependency injection and the REST API. The data plane is plain Java sockets and
thread pools.

## 2. Component diagram

```
                       +-----------------------------------------------+
                       |                Spring context                 |
                       |                                               |
  clients ---TCP:7000-->  TcpProxyServer (SmartLifecycle, phase 10)   |
                       |    | accept thread                           |
                       |    | client pool (setup)                     |
                       |    | relay pool (2 tasks per connection)     |
                       |    |                                          |
                       |    +--> AlgorithmManager --> strategies      |
                       |    +--> BackendRegistry <---+                 |
                       |    |                        |                 |
                       |    +--> MetricsCollector     |                 |
                       |    +--> ConnectionTracker    |                 |
                       |    +--> EventLog             |                 |
                       |                              |                 |
                       |  HealthMonitor (phase 20) ---+                 |
                       |    scheduler + worker pool                     |
                       |                                               |
  browser ---HTTP:8080--> REST controllers -> NetRouteService           |
                       |    | overview / backends / metrics / health /  |
                       |    | algorithm / events                      |
                       |    +--> static dashboard (index.html, JS, CSS)|
                       +-----------------------------------------------+
```

### Component responsibilities

| Component | Responsibility |
|---|---|
| `TcpProxyServer` | Owns the listener, accept loop, client pool, relay pool, connection cap, failover on connect and graceful shutdown. |
| `ProxyConnection` | One proxied connection: two relay tasks, half-close propagation, exactly-once finalization. |
| `MessageObserver` | Optional, read-only counting of newline-delimited messages and RTT samples. Never modifies bytes. |
| `BackendRegistry` | Thread-safe backend map, stable ordering, validation, add/remove/enable/disable. |
| `BackendServer` | Per-backend state machine, counters, latency statistics, health history. |
| `HealthMonitor` | Scheduled real TCP checks, parallel per-backend checks, thresholds and transitions. |
| `AlgorithmManager` | Holds the active algorithm and its strategies; atomic runtime switching. |
| `MetricsCollector` | Global `LongAdder`/`AtomicInteger` counters for connections, bytes, messages, failures and failovers. |
| `ConnectionTracker` | Active connection records plus the 200 most recent completed records. |
| `EventLog` | Bounded 500-entry in-memory event history plus SLF4J structured logging. |
| `NetRouteService` | Aggregates state for the API; the only place that mutates through the registry and algorithm manager. |
| REST controllers | Thin HTTP adapters with Bean Validation and safe error responses. |
| Dashboard | Static HTML/CSS/JS that polls the REST API every 2 seconds and renders charts and tables. |

## 3. Startup lifecycle

1. Spring binds `netroute.*` into `NetRouteProperties` and validates it.
2. `BackendRegistry` is constructed and its `@PostConstruct` method loads the
   configured backends. They start optimistically `HEALTHY` (or `DISABLED` if
   `enabled: false`) so the first client does not wait for a health tick.
3. `TcpProxyServer` starts in `SmartLifecycle` phase 10: creates both thread pools,
   binds the `ServerSocket`, and starts the accept thread.
4. `HealthMonitor` starts in phase 20: one scheduler thread and a fixed worker pool;
   the first check runs immediately, then every `interval-ms`.
5. The embedded Tomcat server exposes the dashboard and REST API on port 8080.

Shutdown runs in reverse phase order: health monitor first, then the proxy, then
Spring/Tomcat. This prevents new checks from racing with proxy shutdown.

## 4. Connection lifecycle

```
client connect
    |
    v
accept()  ->  configure socket (TCP_NODELAY, keepalive, SO_TIMEOUT)
    |
    v
client pool: recordAccepted(), create ConnectionRecord
    |
    v
registry.getEligible()  (enabled && HEALTHY, stable id order)
    |
    v
algorithm.select(eligible)
    |
    v
new Socket().connect(backend, connect-timeout)
    |  failure -> exclude backend, record error, try up to 3 distinct backends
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
backend.recordConnectionClosed(), metrics.recordCompleted(), tracker.complete(),
activeConnections.remove(), event log entry
```

### Connect-time failover

Periodic health checks are not instantaneous. If a backend dies between checks, the
proxy's first connect attempt fails. `connectWithFailover`:

- excludes the failed backend id,
- records `backend.recordConnectionFailure()` and a global error,
- selects again from the remaining eligible backends,
- repeats up to **3 distinct backends**,
- increments `failoverCount` for attempts after the first.

`failoverCount` therefore counts **connection-level connect-time retries**. A
health-check transition to `UNHEALTHY` is a different event: it increments
`backendFailureCount` once per outage and is recorded as `BACKEND_FAILED`.
`failedConnections` counts clients that could not be served at all. These three
counters are intentionally separate and are never summed together.

If no backend can be reached, the client receives
`NETROUTE: no healthy backend available\n` and the connection is closed. The proxy
itself stays alive and keeps accepting new clients.

## 5. Threading model

| Pool / thread | Count (default) | Work | Rejection policy |
|---|---|---|---|
| Accept thread | 1 | `accept()`, socket options, connection cap, submit to client pool | — |
| Client pool | 100 | Select backend, TCP connect, create `ProxyConnection` | `AbortPolicy`; client gets a rejection message |
| Relay pool | 400 | Two blocking relay tasks per connection | `AbortPolicy`; connection is closed and finalized |
| Health scheduler | 1 | Tick every 3 s with fixed delay | — |
| Health workers | 4 | Parallel real TCP checks | Bounded queue; extra checks wait |
| Tomcat | Spring default | Dashboard + REST | — |

Why two tasks per connection? A blocking `InputStream.read()` cannot wait for both
directions at once. Two independent tasks let each direction block on its own
socket. A connection therefore consumes two relay threads for its lifetime, which
is why configuration enforces:

```
relay-threads >= 2 * max-concurrent-connections
```

With defaults: `400 >= 2 * 200`. The client pool only handles setup, so it can be
smaller than the relay pool.

All counters use `LongAdder` or `AtomicInteger`/`AtomicLong`; the registry uses
`ConcurrentHashMap`; mutable backend state and latency statistics are guarded by
small synchronized blocks. No lock is held while performing socket I/O.

## 6. Health-check state machine

States:

| State | Eligible? | Meaning |
|---|---|---|
| `HEALTHY` | yes | Last checks passed; receives new connections. |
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

Details:

- Every check is a real `Socket.connect(host, port, timeout)`. A successful
  three-way handshake counts as success; the socket is then closed immediately.
- Checks for all non-disabled backends run in parallel on the worker pool.
- The scheduler uses `scheduleWithFixedDelay`, so ticks never overlap.
- The scheduler waits for its futures with a bounded timeout. This matters during
  shutdown: `shutdownNow()` can drain queued tasks and leave futures incomplete, so
  an unbounded `join()` could hang the scheduler forever.
- A backend added at runtime (`POST /api/backends`) or re-enabled starts in
  `RECOVERING`; `checkNow` triggers an immediate check, but two successful checks
  (default) are still required before it receives traffic.
- Health-check history is a bounded deque (`history-size`, default 120) used by the
  dashboard chart.

### Why optimistic startup?

If startup backends began `RECOVERING`, the first client would be rejected until two
checks completed. Starting them `HEALTHY` gives immediate service, and the first
failed check(s) remove a dead backend quickly. The connect-time failover path covers
the gap before the failure threshold is reached.

## 7. Load-balancing algorithms

All strategies receive only the **eligible** list (`enabled && HEALTHY`) and return
one backend or `null`. They are stateless with respect to connections except for a
tie-break counter.

- **Round Robin** — `AtomicInteger` index modulo candidate count. If the candidate
  list shrinks or grows, the modulo adapts automatically.
- **Least Connections** — minimum `activeConnections`; ties rotate with an
  `AtomicInteger` so equal backends are used evenly.
- **Adaptive** — lowest weighted score:

  ```
  score = cw * (active / weight)
        + lw * (effectiveLatencyMs / baselineMs)
        + (HEALTHY ? 0 : healthPenalty)
  ```

  `effectiveLatencyMs` is the EWMA of observed request/response RTT (alpha 0.2),
  falling back to the latest health-check latency, then to 0. Ties rotate round
  robin. See [`algorithms.md`](algorithms.md) for worked examples.

Runtime switching (`PUT /api/algorithm`) changes a `volatile` field. Each new
connection reads the current strategy once; existing connections are unaffected.

## 8. Metrics and observability

### Global counters

`MetricsCollector` tracks:

- `totalConnections` — every accepted socket (including rejected ones),
- `activeConnections` — accepted minus completed,
- `successfulConnections` — backend TCP connection established,
- `failedConnections` — no backend reachable or rejected,
- `rejectedConnections` — cap/pool rejections,
- `completedConnections`, total/average/max duration,
- `failoverCount` — connection-level retries after a refused connect,
- `backendFailureCount` — backend health transitions to UNHEALTHY (one per outage),
- `errorCount`,
- bytes to backend/client, client/backend message counts.

`totalConnections = successfulConnections + failedConnections` holds because every
accepted connection either establishes a backend (success) or is classified as a
failure; cap/pool rejections and connections closed during shutdown count as failed.
The connection slot is reserved atomically in the accept loop, so the active count
can never overshoot `max-concurrent-connections`.

### Per-backend counters

`BackendServer` tracks active/total/failed connections, bytes both ways, health
successes/failures, consecutive streaks, availability, last check time/latency,
failure reason, uptime in `HEALTHY`, and RTT statistics (min/max/average/recent
EWMA). All values are read directly by the API; nothing is synthesized.

### Connection records

`ConnectionTracker` keeps active records in a `ConcurrentHashMap` and the 200 most
recent completed records in a synchronized deque. The dashboard shows active
connections first, then recent ones.

### Events

`EventLog` keeps the newest 500 events (sequence, timestamp, type, severity,
backend, connection, message). It also writes structured `type=... backend=...
connection=... message=...` lines through SLF4J. Only safe messages are exposed;
stack traces stay in server logs.

## 9. Graceful shutdown

A graceful stop can be requested with `POST /api/admin/shutdown` (loopback only).
The controller acknowledges the request and closes the Spring context on a separate
thread so the HTTP response can be flushed first. The script
`scripts\stop-netroute.bat` uses this endpoint; `Ctrl+C` in a foreground console has
the same effect through the JVM shutdown hook.

`TcpProxyServer.stop()`:

1. Atomically clears `running`, sets `shuttingDown`.
2. Closes the `ServerSocket`; the accept loop exits.
3. Joins the accept thread (max 2 s).
4. Waits up to `shutdown-grace-ms` for active connections to finish naturally.
5. Marks `expectedClose`, closes remaining `ProxyConnection`s and pending clients.
6. Shuts down the client and relay pools (`shutdown`, then `shutdownNow` after 3 s).
7. Clears tracking sets and logs `SYSTEM_STOPPED`.

`HealthMonitor.stop()` shuts down scheduler and workers and awaits termination.
Spring's graceful shutdown then stops Tomcat. The listener port is immediately
reusable; this is asserted by an integration test that rebinds the same port.

## 10. Resource bounds and failure handling

| Resource | Bound |
|---|---|
| Concurrent proxied connections | `max-concurrent-connections` (200) |
| Client setup queue | 300, then rejection |
| Relay queue | 2000, then connection closed |
| Health workers | 4; checks queue |
| Event history | 500 |
| Recent connections | 200 |
| Health history per backend | 120 samples |
| Message RTT queue | 1000 outstanding requests per connection |
| Socket idle time | `client-idle-timeout-ms` (120 s) |
| Backend connect | `connect-timeout-ms` (2 s) |
| Health connect | `health.timeout-ms` (1 s) |

Failure handling:

- Accept errors: logged, brief sleep, loop continues unless shutting down.
- Backend connect failure: counted, excluded, retried with another backend.
- Relay I/O error: both sockets closed, connection finalized once, `FAILED` status,
  error counted.
- Idle timeout: treated as an error, both sockets closed.
- Unexpected API exception: logged server-side, generic `500` JSON to the client.
- No healthy backend: friendly protocol line, connection closed, proxy stays up.

## 11. Security and robustness notes

- No payload is logged. Event messages contain backend names/addresses and counts,
  not application data.
- Backend ids, names, hosts, ports and weights are validated at the API boundary
  and in the registry.
- API errors never include exception class names or stack traces.
- The dashboard renders all API strings through an HTML-escaping helper.
- The proxy is not a security boundary: it does not terminate TLS, authenticate
  clients, or filter application data. Deploy behind a firewall/TLS terminator if
  needed.
- Health checks prove TCP reachability, not application correctness. A backend that
  accepts connections but returns errors will still be considered healthy; the demo
  `--reject` mode illustrates this limitation.

## 12. Design decisions and trade-offs

| Decision | Why | Trade-off |
|---|---|---|
| Blocking sockets + two relay tasks | Simple, predictable, easy to reason about; real byte streaming | Two platform threads per connection; cap required |
| Fixed pools with `AbortPolicy` | Prevents unbounded queueing and memory growth under overload | Clients may be rejected under extreme load |
| L4 proxying | Works for any TCP protocol, no HTTP assumptions | Cannot do HTTP-aware routing, header injection, TLS termination |
| TCP-connect health checks | Cheap, protocol-agnostic, real | Cannot detect application-level failure |
| Optimistic startup health | No cold-start rejection | A dead backend may receive one failed attempt before checks catch up (mitigated by connect-time failover) |
| Adaptive EWMA latency | Reacts to recent performance without storing all samples | Alpha tuning is workload-dependent |
| In-memory state | No database dependency, easy demo | State resets on restart; single instance only |
| Newline observer | Makes the demo protocol visible in metrics | Only meaningful for line-based, in-order protocols; can be disabled |

## 13. Source map

| Path | Contents |
|---|---|
| `src/main/java/com/netroute/NetRouteApplication.java` | Spring Boot entry point |
| `.../proxy/TcpProxyServer.java` | Listener, accept loop, pools, failover, shutdown |
| `.../proxy/ProxyConnection.java` | Bidirectional relay and finalization |
| `.../proxy/MessageObserver.java` | Optional message/RTT observation |
| `.../health/HealthMonitor.java` | Scheduled TCP checks and transitions |
| `.../model/BackendServer.java` | Backend state machine and metrics |
| `.../model/BackendState.java` | `HEALTHY`, `UNHEALTHY`, `RECOVERING`, `DISABLED` |
| `.../backend/BackendRegistry.java` | Thread-safe registry and validation |
| `.../balancing/*.java` | Strategies and runtime manager |
| `.../metrics/*.java` | Global counters and connection tracking |
| `.../events/*.java` | Event types, severity, bounded log |
| `.../api/*.java` | Controllers, DTOs, exception handler |
| `.../service/NetRouteService.java` | Aggregation facade |
| `src/main/resources/static/*` | Dashboard |
| `backend-demo/*.java` | Standalone demo backends |
| `scripts/*` | Windows automation |
| `src/test/java/*` | Unit, socket integration and API tests |
