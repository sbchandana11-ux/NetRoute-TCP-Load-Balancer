# Viva / Interview Questions

75 questions and answers about NetRoute, grouped by topic. Answers refer to the real
implementation, not to a hypothetical design.

---

## A. Project overview (1–8)

**1. What is NetRoute?**
A Layer-4 TCP load balancer written in Java 21. It accepts client TCP connections on
port 7000, selects a healthy backend with Round Robin, Least Connections or Adaptive,
opens a real TCP connection to that backend, and relays bytes in both directions. A
Spring Boot application on port 8080 exposes a REST API and a live dashboard.

**2. Why is it called a load balancer and not a proxy?**
It is both: a reverse proxy at the transport layer and a load balancer because it
distributes connections across a pool of backends. "Load balancer" emphasises the
selection policy; "proxy" emphasises the byte relay.

**3. What does "Layer 4" mean here?**
NetRoute routes whole TCP connections. It has no HTTP parser and never inspects the
payload for routing decisions. Any TCP protocol works: HTTP, custom text protocols,
binary protocols, TLS (passed through encrypted).

**4. What is the difference between this and NGINX?**
NGINX is a production server with an HTTP-aware reverse proxy, TLS termination, static
file serving and a configuration language. NetRoute is a teaching/demo implementation:
plain Java sockets, an explicit thread model, a small documented algorithm set, and a
dashboard that shows real internal state. NGINX also does L4 `stream` proxying, but its
internals are not visible in the same way.

**5. What are the three main runtime parts?**
The data plane (`TcpProxyServer` + `ProxyConnection`), the control plane
(`HealthMonitor`, `BackendRegistry`, algorithms), and the observability plane
(`MetricsCollector`, `ConnectionTracker`, `EventLog`, REST API, dashboard).

**6. Why Spring Boot at all?**
For configuration binding, dependency injection, the embedded web server and the REST
API. The data plane does not depend on Spring MVC; it only uses Spring for lifecycle
(`SmartLifecycle`) and wiring.

**7. Where does a connection enter and leave the system?**
It enters at the `ServerSocket` bound to port 7000 in `TcpProxyServer` and leaves
through a `Socket` connected to the chosen backend's host and port.

**8. What is the single most important correctness invariant?**
Every accepted connection is finalized exactly once: metrics decrement, the backend's
active counter decrements, the record moves to the recent list, and one event is
written. Double-finalization would corrupt counters; missing finalization would leak
capacity.

---

## B. TCP and sockets (9–20)

**9. Walk through the TCP three-way handshake.**
Client sends `SYN(seq=x)`, server replies `SYN+ACK(seq=y, ack=x+1)`, client sends
`ACK(ack=y+1)`. After that both sides may send data. A successful `Socket.connect()`
means this handshake completed.

**10. How many TCP connections exist per proxied client connection?**
Two: client → NetRoute, and NetRoute → backend. NetRoute is a spliced endpoint; it
terminates both connections and copies bytes between them.

**11. Difference between the listening socket and an accepted socket?**
The listening socket is bound to the port and waits for connections. Each `accept()`
returns a *new* socket representing one established connection. The listening socket
stays open and keeps accepting.

**12. What does `setReuseAddress(true)` do?**
It allows binding a port that is still in `TIME_WAIT` from a previous process. Without
it, restarting a server can fail with "address already in use" even though no process
is listening.

**13. Why `TCP_NODELAY`?**
Nagle's algorithm batches small writes, which adds latency to small request/response
messages, especially combined with delayed ACK. `TCP_NODELAY` sends each write
immediately, favouring interactive latency.

**14. What is a half-close and why does NetRoute care?**
TCP directions close independently. `shutdownOutput()` sends FIN for one direction while
the other stays readable. A request/response protocol may signal "end of request" with
EOF and still expect a response, so NetRoute half-closes instead of closing both
directions.

**15. Why does `ProxyConnection` use two tasks?**
A blocking `read()` waits for one stream only. One task cannot block on client→backend
and backend→client simultaneously, so each direction gets its own relay task.

**16. What happens when one relay direction ends?**
The task calls `destination.shutdownOutput()` and decrements a `remainingDirections`
counter. The connection is finalized only when both directions have finished, which
prevents truncating a pending response.

**17. What is `SO_TIMEOUT` and why set it?**
It bounds a blocking read. NetRoute sets `client-idle-timeout-ms` (120 s) so a silent or
blackholed peer cannot hold relay threads forever.

**18. What is backpressure and where does it occur?**
If the destination is slower than the source, its socket send buffer fills, `write()`
blocks, the relay task stops reading, and TCP flow control shrinks the receive window,
slowing the source. Blocking I/O gives this for free.

**19. What is `TIME_WAIT` and is it a leak?**
The state after the local side closes first; it lasts 2×MSL so late duplicate packets
cannot be confused with a new connection. It is normal, not a leak. It can accumulate
under high connection churn.

**20. What does `ConnectException: Connection refused` mean?**
The SYN reached the host but nothing was listening on the port (or the listener's
backlog rejected it). The OS actively refused, so the failure is immediate rather than
a timeout.

---

## C. Load-balancing algorithms (21–32)

**21. Explain Round Robin.**
Cycle through the eligible backend list: A, B, C, A, B, C. Implemented with an
`AtomicInteger` and `Math.floorMod`, so it is thread-safe, overflow-safe, and adapts
automatically when the candidate list changes size.

**22. When is Round Robin a bad choice?**
When backends have different capacity, or when connections have very different cost
and duration. A slow or overloaded backend still receives its full share.

**23. Explain Least Connections.**
Choose the eligible backend with the fewest active proxied connections. Ties are broken
by a rotating counter so equal backends are used evenly.

**24. What is the weakness of Least Connections?**
It assumes connection count correlates with work. One idle persistent connection counts
the same as one saturated connection.

**25. Write the Adaptive score formula.**
`score = cw × (active / weight) + lw × (effectiveLatencyMs / baselineMs) + (HEALTHY ? 0 : healthPenalty)`.
The lowest score wins; ties rotate round-robin.

**26. Why divide by `weight`?**
A backend with weight 4 can absorb four times the connections of weight 1 at the same
score, modelling higher capacity.

**27. Why normalize latency by a baseline?**
So the latency term is comparable in scale to the connection term. Dividing by 10 ms
means "10 ms contributes one score unit".

**28. What is `effectiveLatencyMs`?**
The recent request/response RTT EWMA if samples exist; otherwise the latest TCP
health-check latency; otherwise 0, which the strategy treats as "unmeasured" and
replaces with the baseline (factor 1.0) so an unmeasured backend is not favoured.

**29. Why EWMA instead of an average?**
It reacts to recent performance without storing every sample, and it damps noise. Alpha
0.2 means a new sample contributes 20%.

**30. What happens to ties?**
Scores within `1e-9` are equal. The tied list keeps id order, and a rotating counter
picks among them, so repeated selections are deterministic but fair.

**31. Can the algorithm change at runtime?**
Yes. `PUT /api/algorithm` sets a `volatile` reference. Each new connection reads the
current strategy once; existing connections are not migrated.

**32. Why is Adaptive the default?**
It uses the most real information (active load, observed latency, weight) and degrades
gracefully when data is missing. It is also the most interesting to demonstrate.

---

## D. Health checks and failover (33–45)

**33. How does a health check work?**
`new Socket().connect(new InetSocketAddress(host, port), timeoutMs)`. Success means the
three-way handshake completed; the socket is then closed immediately.

**34. Why is a TCP connect a valid health check?**
It proves the host is reachable, the port is open, a process is accepting, and the
kernel's accept path works. It is protocol-agnostic and cheap.

**35. What does a TCP health check *not* prove?**
That the application processes requests correctly. A backend can accept connections and
return errors forever and still be "healthy". Application-level checks would be needed.

**36. What are the four backend states?**
`HEALTHY` (eligible), `UNHEALTHY` (failure threshold reached, excluded), `RECOVERING`
(responding but below recovery threshold, excluded), `DISABLED` (administratively off,
checks skipped).

**37. What are the default thresholds and why?**
Failure threshold 3 and recovery threshold 2. Three consecutive failures avoid removing
a backend for a single transient blip; two consecutive successes avoid returning a
flapping backend after one lucky check.

**38. Why `scheduleWithFixedDelay` rather than `scheduleAtFixedRate`?**
With fixed delay, the next tick starts only after the previous one completes, so ticks
never overlap even if checks are slow. Fixed rate could queue up overlapping runs.

**39. How are checks parallelized?**
All non-disabled backends are submitted to a small worker pool (4 threads), and the
scheduler waits for the futures with a bounded timeout.

**40. Why a *bounded* wait for the futures?**
During shutdown, `shutdownNow()` can drain queued tasks so a future never completes. An
unbounded `join()` would hang the scheduler and block shutdown.

**41. Why do startup backends begin `HEALTHY`?**
So the first client is served immediately instead of waiting for a check tick. The risk
is a short window where a dead backend is still eligible; connect-time failover covers
it and the failure threshold removes it quickly.

**42. Why do runtime-added backends begin `RECOVERING`?**
They have no proven health yet. Requiring the recovery threshold prevents a
misconfigured or dead backend from receiving traffic immediately.

**43. What happens if a backend dies between checks?**
The proxy's connect attempt fails. `connectWithFailover` excludes that backend, records
the failure, selects another eligible backend, and retries up to 3 distinct backends.

**44. What does the client see if no backend is reachable?**
`NETROUTE: no healthy backend available\n`, then the connection closes. The proxy stays
alive and keeps accepting new clients.

**45. Why does the rejection path drain input before closing?**
Closing a socket with unread inbound data can cause the OS to send RST, which may
discard the friendly message before the client reads it. Half-close plus a brief drain
makes the message reliable.

---

## E. Concurrency and threading (46–57)

**46. List the thread pools and their sizes.**
Accept thread (1), client setup pool (100), relay pool (400 = 2 × 200 connections),
health scheduler (1), health workers (4), plus Tomcat's threads for the API.

**47. Why is the relay pool twice the connection cap?**
Each connection needs two blocking relay tasks for its lifetime, so
`relay-threads >= 2 × max-concurrent-connections`. Startup validation enforces it.

**48. Why `AbortPolicy` instead of an unbounded queue?**
An unbounded queue turns overload into unbounded memory growth and latency. Aborting
makes overload explicit: the client is rejected with a message, or the connection is
closed and counted.

**49. How is the connection cap enforced?**
An `AtomicInteger` of active connections is incremented on accept; if it exceeds
`max-concurrent-connections`, the client is rejected and the counter is decremented.

**50. Which concurrent collections are used and why?**
`ConcurrentHashMap` for the backend registry and active connections (lock-free reads,
safe concurrent updates); `ArrayDeque` under `synchronized` for bounded histories;
`LongAdder`/`AtomicInteger` for counters.

**51. Where is `synchronized` used and why not everywhere?**
Small blocks around multi-field invariants: state transitions, health history, latency
EWMA. Counters use atomics. No lock is held during socket I/O, which would serialise the
data plane.

**52. What is a `volatile` field used for here?**
The active algorithm reference, backend state, running/shutting-down flags and recent
latency: values read frequently by many threads where visibility matters but
atomicity of a compound update is not required.

**53. How do you avoid double-decrementing a backend's active count?**
Only the finalization path decrements, and it runs once, guarded by an
`AtomicBoolean`/direction counter. The increment happens only after the backend connect
succeeds.

**54. What happens if a relay task throws?**
The connection is closed from both sides, finalized once, marked `FAILED`, and the
global error counter increments. The exception never escapes to the client.

**55. How would you convert this to virtual threads?**
Replace the fixed pools with `Executors.newVirtualThreadPerTaskExecutor()`. Blocking
reads become cheap, so the 2× thread rule disappears. The demo backends already use
virtual threads. NetRoute keeps platform pools deliberately to demonstrate bounded
concurrency.

**56. What is the risk of `Thread.sleep` in the accept loop after an error?**
It briefly stops accepting. NetRoute uses a short sleep to avoid a hot error loop (for
example, file-descriptor exhaustion) and checks the shutdown flag so it does not delay
shutdown.

**57. How do you prove there are no thread leaks?**
The graceful-shutdown integration test records threads whose names start with
`netroute-` before and after shutdown and asserts none remain alive.

---

## F. Metrics and observability (58–65)

**58. Name the main global counters.**
Total, active, successful, failed, rejected and completed connections; backend-failure
count (health transitions to `UNHEALTHY`), connection-failover count (connect-time
retries after a refused connect), error count; bytes to backend and to client; client
and backend message counts; average and max connection duration. A backend failure and
a connection failover are deliberately separate metrics.

**59. What is the relationship between total, successful and failed?**
Every accepted connection either establishes a backend (`successful`) or fails
(`failed`, including rejections), so `total = successful + failed`.

**60. How are bytes counted?**
The relay loop adds the number of bytes actually read/written per direction. They are
real relayed bytes, not payload sizes inferred from messages.

**61. How are messages and RTT measured?**
An optional `MessageObserver` counts `\n` bytes in both directions for the documented
line protocol and matches a client request line with the next backend response line to
produce an RTT sample. Forwarding is always byte-for-byte; observation can be disabled.

**62. Why is client-measured latency higher than proxy RTT?**
The client measures from its own write to its own read, including thread scheduling,
proxy queues, JIT warm-up and machine load. Proxy RTT starts when the proxy sees the
request and ends when it sees the response.

**63. Why does `activeConnections` return to zero after a load test?**
Every connection is finalized exactly once. The integration tests assert zero after
concurrent load, which is the counter-leak check.

**64. What is the event log and why is it bounded?**
A 500-entry in-memory deque of structured events (sequence, timestamp, type, severity,
backend, connection, message) plus SLF4J logging. Bounding it prevents unbounded memory
growth in a long-running process.

**65. Are stack traces exposed to the dashboard?**
No. `GlobalExceptionHandler` logs the exception server-side and returns a sanitized JSON
body with status, message and path only.

---

## G. Reliability, shutdown and limits (66–71)

**66. Describe the graceful shutdown sequence.**
Clear `running`, close the `ServerSocket`, join the accept thread, wait up to
`shutdown-grace-ms` for active connections, close the rest, shut down both pools
(`shutdown`, then `shutdownNow` after 3 s), clear tracking sets, log `SYSTEM_STOPPED`.

**67. How can shutdown be triggered?**
`POST /api/admin/shutdown` from loopback (used by the script), `Ctrl+C` in a foreground
console via the JVM shutdown hook, or Spring's context close.

**68. Why does the stop script use an HTTP endpoint instead of `taskkill`?**
A hidden-window console JVM on Windows does not receive a graceful `taskkill` signal, so
it would have to be forced. The endpoint closes the Spring context on a separate thread,
so the proxy drains and releases the listener first.

**69. How do you show the port is really released?**
An integration test rebinds the same port immediately after shutdown. If the listener
were still open, the bind would fail.

**70. What happens under extreme overload?**
The connection cap rejects excess clients; the setup queue (300) and relay queue (2000)
reject when full. Rejections are counted and the client receives a short message. Memory
stays bounded.

**71. How is configuration validated?**
Bean Validation on `NetRouteProperties` (ports, thresholds, algorithm, backend
definitions) plus an explicit invariant check that
`relayThreads >= 2 × maxConcurrentConnections`. Startup fails fast with a clear message.

---

## H. Design, testing and extension (72–75)

**72. What are the main limitations of this design?**
Connection-level rather than request-level balancing; TCP-only health (no application
checks); no session affinity; no TLS termination or authentication; single instance with
in-memory state; one platform thread pair per connection.

**73. How would you make health checks application-aware?**
Add a pluggable check type: for the demo protocol, send `PING` and require `PONG` within
a timeout; for HTTP, a `GET /health` with a 2xx status. Keep TCP as the default and
record the check type in the event log.

**74. How would you scale NetRoute horizontally?**
Run multiple instances behind a VIP or DNS, make backend state shared (or accept
per-instance health), and use a shared metrics/event sink. The data plane is stateless
per connection, so instances can be added freely.

**75. What did the failover demo reveal, and what was the fix?**
Adaptive could starve a recovered backend: it kept its stale pre-failure EWMA, scored
worse, never received traffic, and therefore never refreshed the sample. The fix discards
the recent EWMA on `UNHEALTHY`/`DISABLED`, treats the first post-recovery sample as the
new EWMA, and floors health-check latency at 1 ms so loopback checks remain positive.
A unit test covers it, and the live demo now shows traffic returning to the recovered
backend.
