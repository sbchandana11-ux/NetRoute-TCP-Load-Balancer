# Load-Balancing Algorithms

NetRoute exposes three algorithms. They all receive the same input: the list of
**eligible** backends (`enabled == true` and `state == HEALTHY`), sorted by backend
id for deterministic behaviour. A strategy returns exactly one backend, or `null`
when the list is empty.

You can switch algorithms at runtime from the dashboard or with:

```powershell
Invoke-RestMethod -Method Put -Uri http://localhost:8080/api/algorithm `
  -ContentType "application/json" -Body '{"algorithm":"LEAST_CONNECTIONS"}'
```

Each new connection reads the current algorithm once; existing connections are not
migrated.

---

## 1. Round Robin

### Idea

Assign connections cyclically: A → B → C → A → B → C. Every backend gets the same
number of connections over time, regardless of current load.

### Implementation

```java
int index = Math.floorMod(counter.getAndIncrement(), candidates.size());
return candidates.get(index);
```

- `counter` is an `AtomicInteger`; concurrent selections get distinct values.
- `Math.floorMod` handles integer overflow and guarantees an index in range.
- The candidate list is rebuilt from the registry on every selection, so removed,
  disabled or unhealthy backends are skipped automatically. When the list shrinks
  from three to two, the cycle simply continues modulo two.

### Properties

| Pros | Cons |
|---|---|
| Simple, predictable, even distribution | Ignores current load and latency |
| No per-backend state needed | A slow backend still receives its full share |
| Naturally spreads short connections | Can overload a backend that is already busy |

### Best for

Homogeneous backends, similar request costs, short connections, and demonstrations
where an even A/B/C cycle is easy to verify.

### Example

With eligible `[Backend-A, Backend-B, Backend-C]` and six connections:

```
1 A   2 B   3 C   4 A   5 B   6 C
```

With `Backend-B` unhealthy, the eligible list is `[A, C]`:

```
1 A   2 C   3 A   4 C ...
```

The counter is not reset; it simply wraps around the new list size.

---

## 2. Least Connections

### Idea

Send the next connection to the backend with the fewest active proxied connections.
This adapts to long-lived sessions and uneven connection lifetimes.

### Implementation

```java
int minimum = min(activeConnections);
List<BackendServer> tied = candidates with active == minimum;
int index = floorMod(tieBreaker.getAndIncrement(), tied.size());
return tied.get(index);
```

- `activeConnections` is incremented only after the backend TCP connection succeeds.
- It is decremented exactly once when the proxied connection is finalized.
- Ties are broken by a rotating counter, so two equally loaded backends are used
  alternately instead of always choosing the first.

### Properties

| Pros | Cons |
|---|---|
| Reacts to current connection load | Assumes connection count ≈ work |
| Handles long-lived sessions well | One idle connection counts the same as one busy connection |
| Ties are spread evenly | Does not consider latency or backend capacity |

### Best for

Long-lived TCP sessions (databases, streaming, persistent application protocols)
where connection count is a reasonable proxy for load.

### Example

| Backend | Active | Selected? |
|---|---|---|
| A | 8 | no |
| B | 3 | **yes** |
| C | 5 | no |

If B and C both have 2 active connections, the rotating tie-break alternates between
them: B, C, B, C…

### Interaction with failures

If a backend becomes `UNHEALTHY`, it disappears from the candidate list and its
active count stops mattering for selection. Existing connections may continue until
they close; new connections go to the remaining backends.

---

## 3. Adaptive (default)

### Idea

Score every eligible backend using normalized current load and observed latency.
The lowest score wins. The score is recomputed for every connection from live
metrics.

### Formula

```
score = connectionWeight × (activeConnections ÷ weight)
      + latencyWeight    × (effectiveLatencyMs ÷ latencyBaselineMs)
      + (state == HEALTHY ? 0 : healthPenalty)
```

Default weights:

| Parameter | Default | Meaning |
|---|---|---|
| `connection-weight` (`cw`) | `1.0` | How much current load matters |
| `latency-weight` (`lw`) | `1.0` | How much latency matters |
| `latency-baseline-ms` | `10.0` | Latency that contributes one score unit |
| `health-penalty` | `100.0` | Defensive penalty for a non-healthy backend |

### Effective latency

`BackendServer.getEffectiveLatencyMs()` uses, in order:

1. **Recent request/response RTT** if the message observer has samples. This is an
   EWMA with alpha `0.2`:
   `recent = 0.2 × sample + 0.8 × recent`.
2. **Latest TCP health-check latency** if no request samples exist.
3. **0**, which the strategy treats as "unmeasured" and replaces with the baseline
   so the latency term is `lw × 1.0` instead of zero. An unmeasured backend is
   therefore not artificially favoured.

### Tie-breaking

Scores within `1e-9` are considered equal. The tied list preserves candidate order
(id order), and a rotating `AtomicInteger` chooses among them, so equal backends are
used evenly.

### Worked example 1 — mixed load, weight and latency

Configuration: `cw = 1`, `lw = 1`, baseline `10 ms`.

| Backend | Weight | Active | Recent RTT | Score calculation | Score |
|---|---|---|---|---|---|
| A | 1 | 4 | 6 ms | `1×(4/1) + 1×(6/10)` | **4.6** |
| B | 2 | 6 | 12 ms | `1×(6/2) + 1×(12/10)` | **4.2** |
| C | 1 | 1 | 18 ms | `1×(1/1) + 1×(18/10)` | **2.8** |

C wins despite being the slowest, because it has far fewer active connections.
B beats A because its weight of 2 halves its load term.

### Worked example 2 — weight matters

`cw = 1`, `lw = 0` (ignore latency for clarity).

| Backend | Weight | Active | Load term | Score |
|---|---|---|---|---|
| A | 1 | 4 | `4/1` | 4.0 |
| B | 4 | 12 | `12/4` | **3.0** |

B wins even with more active connections because it is four times stronger.

### Worked example 3 — latency matters

`cw = 0`, `lw = 1`, baseline `10 ms`, both idle.

| Backend | RTT | Latency term | Score |
|---|---|---|---|
| A | 50 ms | `50/10` | 5.0 |
| B | 2 ms | `2/10` | **0.2** |

B wins decisively. This is the behaviour observed in the live demo after traffic
establishes a low RTT for one backend.

### Worked example 4 — unmeasured backend

`cw = 1`, `lw = 1`, baseline `10 ms`, A has 1 active and no RTT samples, B has 0
active and no samples.

| Backend | Load | Latency term | Score |
|---|---|---|---|
| A | 1.0 | `1.0` (baseline) | 2.0 |
| B | 0.0 | `1.0` (baseline) | **1.0** |

B wins on load; neither is favoured or punished for missing latency data.

### Worked example 5 — health penalty

Candidates are normally filtered to `HEALTHY` before scoring, so the penalty is
defensive. If an `UNHEALTHY` backend were passed in (for example in a unit test):

```
healthy:    score = 1.0 + 1.0 + 0     = 2.0
unhealthy:  score = 1.0 + 1.0 + 100   = 102.0
```

The healthy backend wins by a wide margin.

### Tuning guidance

| Goal | Adjustment |
|---|---|
| Spread connections more evenly | Increase `connection-weight` |
| Favour the fastest backend | Increase `latency-weight` |
| Ignore latency | Set `latency-weight: 0` |
| Make weights dominate | Increase `connection-weight` and give strong backends higher `weight` |
| React faster to latency changes | Lower the EWMA alpha in code (currently 0.2) or reduce the baseline |
| Avoid oscillation | Keep both weights balanced and use a baseline near typical RTT |

### Properties

| Pros | Cons |
|---|---|
| Uses real load and real latency | More parameters to tune |
| Weight-aware capacity | EWMA lags sudden changes |
| Ties spread evenly | Still connection-level, not request-level |
| Degrades gracefully with missing data | Score units are heuristic, not physical |

### Best for

Heterogeneous backends, variable latency, and demonstrations where the selected
backend should visibly react to real measurements.

---

## 4. Comparison

| Criterion | Round Robin | Least Connections | Adaptive |
|---|---|---|---|
| Uses active connections | no | yes | yes |
| Uses latency | no | no | yes |
| Uses backend weight | no | no | yes |
| Reacts to slow backend | no | indirectly | yes |
| Per-connection state | counter only | counter only | counter only |
| Predictable cycle | yes | no | no |
| Tuning required | none | none | weights/baseline |
| Default | no | no | **yes** |

## 5. Behaviour under failure and recovery

All algorithms share the same eligibility filter:

```
eligible = enabled && state == HEALTHY
```

- When a backend reaches the failure threshold, it is removed from the candidate
  list. The next selection simply sees a shorter list.
- When a backend is `RECOVERING`, it is still excluded until it passes the recovery
  threshold.
- When it becomes `HEALTHY` again, it reappears in the list; Round Robin resumes its
  cycle, Least Connections compares its now-zero active count, and Adaptive scores
  it with its fresh latency sample.
- If the selected backend refuses the TCP connection, `TcpProxyServer` excludes it
  and selects again from the remaining eligible backends (up to three attempts).
  This connect-time failover is independent of the algorithm.

## 6. What the dashboard shows

- **Traffic distribution** — real total connections per backend.
- **Health-check latency** — TCP handshake time per check.
- **Backend cards** — active/total connections, average RTT, checks, availability.
- **Algorithm panel** — active algorithm and the four adaptive parameters.

Switch to Round Robin and open a few connections to see an even A → B → C cycle.
Switch to Least Connections while holding connections open to see new ones go to the
least-loaded backend. Switch to Adaptive and generate traffic to see the lowest
score win. The exact sequence depends on live state, which is the point: no metric is
fabricated.

## 7. Limitations and possible extensions

- **No weighted Round Robin** as a separate algorithm; weight is only used by
  Adaptive.
- **No least-response-time** algorithm; Adaptive approximates it.
- **No request-level balancing**; NetRoute is Layer 4 and routes whole connections.
- **No session affinity** across connections.
- **No slow-start**; a recovered backend immediately receives its algorithm's share.
  A production system might ramp traffic gradually.
- **No outlier ejection** based on application errors; health is TCP-level.
- **EWMA alpha is a constant** (0.2) rather than configurable.
- Possible extensions: consistent hashing, weighted least connections, HTTP-aware
  checks, circuit breaking, and per-client rate limiting.
