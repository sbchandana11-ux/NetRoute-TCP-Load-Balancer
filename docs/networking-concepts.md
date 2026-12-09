# Networking Concepts Behind NetRoute

This document explains the TCP and load-balancing theory that the implementation
relies on, and points to the exact code that applies each concept.

## 1. Where NetRoute sits: Layer 4 vs Layer 7

The OSI transport layer (Layer 4) is TCP/UDP. The application layer (Layer 7) is
HTTP, FTP, DNS, custom protocols, and so on.

| | Layer 4 (NetRoute) | Layer 7 (e.g. NGINX HTTP proxy) |
|---|---|---|
| Unit of routing | TCP connection | HTTP request |
| Parses payload? | No | Yes |
| Protocol support | Any TCP protocol | HTTP/HTTPS/gRPC |
| Routing signals | Backend health, active connections, RTT | URL, headers, cookies, method |
| TLS | Passes through encrypted bytes | Can terminate TLS |
| Overhead | Low | Higher (parsing/buffering) |

NetRoute accepts a connection, chooses a backend once, and then copies bytes. It
never looks inside the payload for routing decisions. The optional message observer
counts newline bytes for metrics, but forwarding remains byte-for-byte.

## 2. The TCP three-way handshake

Before application bytes flow, TCP establishes state on both hosts:

```
Client                              Server
  | ---- SYN (seq=x) ----------------> |
  | <--- SYN+ACK (seq=y, ack=x+1) ---- |
  | ---- ACK (ack=y+1) --------------> |
  | ========= data can flow ========= |
```

- `SYN` announces a new connection and an initial sequence number.
- `SYN+ACK` acknowledges the client and announces the server's sequence number.
- `ACK` completes establishment.

A successful `Socket.connect()` means this handshake completed: the server's port is
open, a process is listening, and the kernel accepted the connection. That is why a
TCP connect is a meaningful health check.

When NetRoute connects to a backend, there are **two** handshakes per proxied
connection: client→NetRoute and NetRoute→backend. NetRoute is a spliced endpoint,
not a packet forwarder; it terminates both TCP connections and copies the payload.

## 3. Sockets, bind, listen, accept

A server socket follows this sequence:

```java
ServerSocket server = new ServerSocket();
server.setReuseAddress(true);
server.bind(new InetSocketAddress(7000), backlog);
Socket client = server.accept();          // blocks until a connection arrives
```

- `bind` associates the socket with a local address/port.
- `listen` (implicit in `ServerSocket`) tells the kernel to queue incoming
  connections. The backlog bounds the queue of completed/partial handshakes.
- `accept` removes one established connection from the queue and returns a new
  socket for that connection. The listening socket stays open.

The **listening socket** and the **accepted socket** are different objects. In
NetRoute, the accept thread owns the listening socket; each accepted socket is
handed to a client-pool task, then to two relay tasks.

`setReuseAddress(true)` allows rebinding a port in `TIME_WAIT` and makes restart
behaviour predictable. The integration test rebinds the proxy port immediately after
shutdown to prove it was released.

## 4. Blocking I/O and thread-per-direction

`InputStream.read()` blocks until at least one byte is available or the stream ends.
A single thread cannot simultaneously block reading client→backend and
backend→client. NetRoute therefore uses two tasks per connection:

```
relay task 1: client.getInputStream()  -> backend.getOutputStream()
relay task 2: backend.getInputStream() -> client.getOutputStream()
```

This is the classic blocking "thread per direction" model. It is simple and has
predictable performance, but each connection consumes two platform threads while it
is open. NetRoute bounds that cost with:

- `max-concurrent-connections` (200),
- a relay pool sized `2 × max` (400),
- an idle socket timeout (120 s) so dead peers cannot hold threads forever.

Alternatives:

- **NIO/selector**: one thread can multiplex many sockets, but the code becomes
  event-driven and more complex.
- **Virtual threads** (Java 21): cheap blocking threads, excellent fit for this
  pattern. NetRoute deliberately uses platform pools to demonstrate explicit
  `ExecutorService`, queue bounds and rejection policies; the demo backends use
  virtual threads.

## 5. Half-close: shutdownOutput vs close

TCP is full-duplex: each direction has its own FIN. A client can finish sending
(half-close) while still expecting a response. This is common in request/response
protocols that signal "end of request" with EOF.

NetRoute handles this correctly:

```java
while ((read = in.read(buffer)) != -1) { ... }
destination.shutdownOutput();   // send FIN, keep reading the other direction
```

- `shutdownOutput()` sends FIN on the destination but leaves the reverse direction
  readable.
- `close()` would tear down both directions and could truncate a pending response.
- A connection is finalized only after **both** relay tasks finish
  (`remainingDirections` reaches 0), guaranteeing exactly-once cleanup.

## 6. TCP states you will see

| State | Meaning |
|---|---|
| `LISTEN` | A server socket is waiting for connections. |
| `SYN_SENT` | A client called `connect()` and is waiting for `SYN+ACK`. |
| `ESTABLISHED` | Both sides can exchange data. |
| `FIN_WAIT_1/2` | Local side sent FIN; waiting for the peer's FIN/ACK. |
| `CLOSE_WAIT` | Peer sent FIN; local application has not closed yet. Many of these indicate a leak. |
| `TIME_WAIT` | Local side closed first; waits 2×MSL so late packets cannot confuse a new connection. |
| `CLOSED` | No connection state. |

`TIME_WAIT` is normal on the side that initiates close. It can accumulate on a busy
proxy or load generator, but it does not mean the port is still serving. On Windows,
`Get-NetTCPConnection -State TimeWait` shows them.

## 7. Nagle's algorithm, delayed ACK and TCP_NODELAY

Nagle's algorithm batches small writes to reduce packet count. Delayed ACK waits a
short time before acknowledging. Together they can add latency to small
request/response messages (the classic "Nagle + delayed ACK" interaction).

NetRoute sets `TCP_NODELAY` on both client and backend sockets and flushes after
each relayed chunk. This favours interactive latency over packet efficiency, which
is the right trade-off for a demo/load-balancer front end. For bulk transfer,
disabling `TCP_NODELAY` could improve throughput.

## 8. Keepalive and idle timeouts

- `SO_KEEPALIVE` lets the OS probe idle connections and eventually reap dead peers.
  Defaults are often measured in hours, so it is not a substitute for an application
  timeout.
- `SO_TIMEOUT` (`setSoTimeout`) makes a blocking read throw `SocketTimeoutException`
  after a configured idle period. NetRoute sets `client-idle-timeout-ms` (120 s) on
  both client and backend sockets. On timeout, the connection is closed and counted
  as failed.
- Connect timeout (`Socket.connect(addr, timeout)`) bounds the handshake. NetRoute
  uses 2 s for backends and 1 s for health checks.

Timeouts are essential for bounded resources: without them, a blackholed peer can
hold relay threads indefinitely.

## 9. Backpressure and buffering

A relay loop reads into an 8 KB buffer and writes the same bytes. If the destination
is slower than the source, the destination's socket send buffer fills, `write()`
blocks, and the relay task stops reading. TCP flow control then shrinks the
receive window, which slows the source. This is **backpressure**, and it happens
naturally with blocking I/O.

NetRoute does not buffer whole messages or unbounded queues of payload bytes. It
only holds one buffer per relay task, plus bounded metadata queues. That keeps
memory predictable under load.

## 10. Connection failure modes

| Failure | What NetRoute sees | Response |
|---|---|---|
| Process not listening | `ConnectException: Connection refused` | Health check failure; connect-time failover |
| Host unreachable / firewall drop | Connect timeout | Same; threshold eventually marks `UNHEALTHY` |
| Backend accepts then closes | Connect succeeds; relay EOF/error | Connection `FAILED`; health check may still pass |
| Backend hangs | No response; idle timeout | Connection closed as failed after 120 s |
| Half-open connection | No FIN, no data | Keepalive/idle timeout eventually reaps it |
| Proxy overloaded | Pool/queue full | Client receives a rejection message |

A key distinction: **TCP health** (port open) is not **application health** (correct
responses). A backend can accept connections and return errors forever; TCP checks
will call it healthy. Application-aware checks (HTTP status, protocol ping) would be
needed to catch that. This is a documented limitation, and the demo `--reject` mode
exists to illustrate it.

## 11. Health checks

NetRoute performs an active health check:

```
Socket s = new Socket();
s.connect(new InetSocketAddress(host, port), timeoutMs);
// success = handshake completed
s.close();
```

Properties:

- **Active** rather than passive: failures are detected even with no client traffic.
- **Protocol-agnostic**: works for any TCP service.
- **Parallel**: all backends are checked concurrently on a small worker pool.
- **Thresholded**: one transient failure does not remove a backend; three
  consecutive failures do (default).
- **Recovery-aware**: two consecutive successes are required before returning to
  the pool, avoiding flapping.

The cost is one TCP handshake per backend per interval. At 3 s intervals and a few
backends, that is negligible.

## 12. Load-balancing concepts

### Round Robin

Requests are assigned cyclically. It is simple, stateless per request, and fair when
all backends have similar capacity and request cost. It ignores current load: a slow
backend still gets its turn.

### Least Connections

The backend with the fewest active connections wins. This adapts to long-lived or
unevenly priced connections. It assumes connection count correlates with load, which
is usually true for TCP sessions but not always (one connection can be idle, another
can be saturated).

### Adaptive / weighted score

NetRoute combines normalized load and observed latency:

```
score = cw × (active / weight) + lw × (latency / baseline) + healthPenalty
```

- Dividing by `weight` lets a stronger backend absorb more connections.
- Latency is normalized by a baseline so the two terms have comparable scale.
- EWMA smooths noisy RTT samples.
- The lowest score wins; ties rotate so equal backends are not starved.

No algorithm is universally best. Round Robin is predictable; Least Connections
handles long sessions; Adaptive handles heterogeneous latency and capacity. NetRoute
lets you switch at runtime to demonstrate the difference.

### Session persistence

NetRoute is connection-level, not session-level. All bytes of one TCP connection go
to the same backend, so protocols that keep state per connection work naturally.
There is no cookie or source-IP affinity across separate connections. A client that
opens a new connection may land on a different backend. Stateful applications would
need shared state or an affinity layer.

## 13. Concurrency and consistency

The proxy is highly concurrent:

- the accept thread creates connections,
- client-pool threads select backends and connect,
- relay threads copy bytes,
- health workers mutate backend state,
- API threads read state and mutate the registry,
- the dashboard polls.

NetRoute uses:

- `ConcurrentHashMap` for the backend registry and active connection map,
- `LongAdder`/`AtomicInteger` for counters,
- `volatile` for state read by many threads (state, running flags, latency),
- small `synchronized` blocks for multi-field invariants (state transitions,
  health history, latency EWMA).

Counters are monotonic and never decremented below zero. A connection's active
counter is incremented only after the backend TCP connection succeeds and
decremented exactly once during finalization. That invariant is tested under 40
concurrent clients.

## 14. Observability: what the numbers mean

- **Total connections** counts accepted client sockets, including rejected ones.
- **Successful** counts connections that established a backend socket.
- **Failed** counts no-backend/rejected outcomes.
- **Active** is accepted minus completed; it should return to zero after load.
- **Bytes to backend/client** are actual relayed byte counts, not payload sizes
  inferred from messages.
- **Client/backend messages** are newline counts (demo protocol only).
- **RTT** is measured from the client's newline write to the backend's newline
  response, as observed inside the proxy. It includes proxy scheduling and backend
  processing, so it is an application-visible round trip, not pure network latency.
- **Health-check latency** is the TCP handshake time, typically sub-millisecond on
  localhost.

## 15. Security considerations for a TCP proxy

- **No TLS termination**: encrypted bytes pass through unchanged. NetRoute cannot
  inspect or route on encrypted content.
- **No authentication**: anyone who can reach port 7000 can use the proxy. Put it
  behind a firewall or add an authenticating front end.
- **No payload logging**: only metadata and counts are logged.
- **Input validation**: backend definitions are validated; ids are restricted to a
  safe character set; API errors are sanitized.
- **Resource limits**: connection cap, bounded queues, idle timeout and pool
  rejection protect the proxy from trivial exhaustion.
- **Backend trust**: the proxy connects to configured hosts; do not let untrusted
  users add arbitrary backends (the demo API has no auth by design).

## 16. Glossary

| Term | Meaning |
|---|---|
| Backlog | Kernel queue of pending/established connections for a listening socket. |
| Backpressure | Flow control that slows a fast producer when the consumer is slow. |
| EWMA | Exponentially weighted moving average; recent samples matter more. |
| FIN | TCP flag meaning "no more data from this side". |
| Half-close | Closing one direction of a TCP connection while keeping the other open. |
| L4/L7 | Transport layer / application layer of the OSI model. |
| RTT | Round-trip time between a request and its response. |
| SO_TIMEOUT | Socket read timeout. |
| TIME_WAIT | Waiting state after the local side closes first, to absorb late packets. |
| VIP | Virtual IP address representing a service, often fronted by a load balancer. |
