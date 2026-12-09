package com.netroute.model;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Runtime state and metrics for one backend server.
 *
 * <p>This object is shared by the proxy threads, the health-check scheduler, the
 * REST API and the dashboard. All mutable metrics are atomics or guarded by
 * {@code synchronized}; no metric is simulated.</p>
 */
public class BackendServer {

    private static final double EWMA_ALPHA = 0.2;

    private final String id;
    private final String name;
    private final String host;
    private final int port;
    private final int weight;
    private final long registeredAtEpochMs;

    private volatile boolean enabled;
    private volatile BackendState state;

    private volatile long lastStatusChangeEpochMs;
    private volatile long healthySinceEpochMs;
    private volatile long lastHealthCheckEpochMs;
    private volatile long lastHealthCheckLatencyMs;
    private volatile String lastFailureReason;

    private final AtomicInteger activeConnections = new AtomicInteger();
    private final LongAdder totalConnections = new LongAdder();
    private final LongAdder failedConnections = new LongAdder();
    private final LongAdder bytesToBackend = new LongAdder();
    private final LongAdder bytesToClient = new LongAdder();

    private final LongAdder healthCheckSuccesses = new LongAdder();
    private final LongAdder healthCheckFailures = new LongAdder();
    private final AtomicInteger consecutiveHealthFailures = new AtomicInteger();
    private final AtomicInteger consecutiveHealthSuccesses = new AtomicInteger();

    private final AtomicLong responseSamples = new AtomicLong();
    private final AtomicLong totalResponseMicros = new AtomicLong();
    private final AtomicLong minResponseMicros = new AtomicLong(Long.MAX_VALUE);
    private final AtomicLong maxResponseMicros = new AtomicLong();
    private volatile double recentResponseMs;
    private final Object latencyLock = new Object();

    private final Deque<HealthSample> healthHistory = new ArrayDeque<>();
    private final int healthHistoryCapacity;

    /** Total time spent in HEALTHY state since registration (for uptime). */
    private long accumulatedHealthyMillis;

    private final Object stateLock = new Object();

    public BackendServer(String id, String name, String host, int port, int weight,
                         boolean enabled, BackendState initialState, int healthHistoryCapacity) {
        this.id = id;
        this.name = name;
        this.host = host;
        this.port = port;
        this.weight = weight;
        this.enabled = enabled;
        this.registeredAtEpochMs = System.currentTimeMillis();
        this.lastStatusChangeEpochMs = registeredAtEpochMs;
        this.healthHistoryCapacity = Math.max(10, healthHistoryCapacity);
        if (!enabled) {
            this.state = BackendState.DISABLED;
        } else {
            this.state = initialState == BackendState.DISABLED ? BackendState.RECOVERING : initialState;
            if (this.state == BackendState.HEALTHY) {
                this.healthySinceEpochMs = registeredAtEpochMs;
            }
        }
    }

    // ------------------------------------------------------------------
    // Identity and configuration
    // ------------------------------------------------------------------

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public String getAddress() {
        return host + ":" + port;
    }

    public int getWeight() {
        return weight;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public long getRegisteredAtEpochMs() {
        return registeredAtEpochMs;
    }

    public BackendState getState() {
        return state;
    }

    public boolean isEligible() {
        return enabled && state == BackendState.HEALTHY;
    }

    public long getLastStatusChangeEpochMs() {
        return lastStatusChangeEpochMs;
    }

    public long getLastHealthCheckEpochMs() {
        return lastHealthCheckEpochMs;
    }

    public long getLastHealthCheckLatencyMs() {
        return lastHealthCheckLatencyMs;
    }

    public String getLastFailureReason() {
        return lastFailureReason;
    }

    public int getConsecutiveHealthFailures() {
        return consecutiveHealthFailures.get();
    }

    public int getConsecutiveHealthSuccesses() {
        return consecutiveHealthSuccesses.get();
    }

    // ------------------------------------------------------------------
    // Connection counters
    // ------------------------------------------------------------------

    public int getActiveConnections() {
        return activeConnections.get();
    }

    public long getTotalConnections() {
        return totalConnections.sum();
    }

    public long getFailedConnections() {
        return failedConnections.sum();
    }

    public long getBytesToBackend() {
        return bytesToBackend.sum();
    }

    public long getBytesToClient() {
        return bytesToClient.sum();
    }

    /** Called after a TCP connection to this backend was established. */
    public void recordConnectionOpened() {
        activeConnections.incrementAndGet();
        totalConnections.increment();
    }

    /** Called exactly once when a proxied connection to this backend ends. */
    public void recordConnectionClosed() {
        // updateAndGet keeps the counter from ever going negative if cleanup runs twice.
        activeConnections.updateAndGet(value -> value > 0 ? value - 1 : 0);
    }

    /** Called when NetRoute could not connect to this backend. */
    public void recordConnectionFailure() {
        failedConnections.increment();
    }

    public void recordBytesToBackend(long bytes) {
        if (bytes > 0) {
            bytesToBackend.add(bytes);
        }
    }

    public void recordBytesToClient(long bytes) {
        if (bytes > 0) {
            bytesToClient.add(bytes);
        }
    }

    // ------------------------------------------------------------------
    // Latency metrics
    // ------------------------------------------------------------------

    /**
     * Records one application-level request/response round trip. Only called when the
     * optional newline-delimited demo-protocol observer sees a complete response.
     */
    public void recordResponseLatencyMicros(long micros) {
        if (micros < 0) {
            return;
        }
        synchronized (latencyLock) {
            responseSamples.incrementAndGet();
            totalResponseMicros.addAndGet(micros);
            minResponseMicros.accumulateAndGet(micros, Math::min);
            maxResponseMicros.accumulateAndGet(micros, Math::max);
            double sampleMs = micros / 1000.0;
            // A zero EWMA means "no recent sample" (fresh backend or after recovery),
            // so the first new sample becomes the EWMA instead of being diluted.
            recentResponseMs = recentResponseMs <= 0
                    ? sampleMs
                    : (EWMA_ALPHA * sampleMs) + ((1 - EWMA_ALPHA) * recentResponseMs);
        }
    }

    /**
     * Discards the recent latency EWMA after a failure or while disabling, so stale
     * pre-failure measurements cannot keep a recovered backend out of the routing pool.
     * Cumulative min/max/average statistics are intentionally kept for history.
     */
    public void resetRecentLatency() {
        synchronized (latencyLock) {
            recentResponseMs = 0;
        }
    }

    public long getResponseSamples() {
        return responseSamples.get();
    }

    public double getAverageResponseTimeMs() {
        long samples = responseSamples.get();
        return samples == 0 ? 0 : (totalResponseMicros.get() / (double) samples) / 1000.0;
    }

    public double getRecentResponseTimeMs() {
        return recentResponseMs;
    }

    public double getMinResponseTimeMs() {
        long value = minResponseMicros.get();
        return value == Long.MAX_VALUE ? 0 : value / 1000.0;
    }

    public double getMaxResponseTimeMs() {
        return maxResponseMicros.get() / 1000.0;
    }

    /**
     * Latency used by the adaptive algorithm: recent observed request/response RTT when
     * available, otherwise the latest TCP health-check latency.
     */
    public double getEffectiveLatencyMs() {
        if (recentResponseMs > 0) {
            return recentResponseMs;
        }
        if (lastHealthCheckLatencyMs > 0) {
            return lastHealthCheckLatencyMs;
        }
        return 0;
    }

    // ------------------------------------------------------------------
    // Health checks and state machine
    // ------------------------------------------------------------------

    public long getHealthCheckSuccesses() {
        return healthCheckSuccesses.sum();
    }

    public long getHealthCheckFailures() {
        return healthCheckFailures.sum();
    }

    /** Null until at least one health check has completed. */
    public Double getAvailabilityPercent() {
        long successes = healthCheckSuccesses.sum();
        long failures = healthCheckFailures.sum();
        long total = successes + failures;
        if (total == 0) {
            return null;
        }
        return (successes * 100.0) / total;
    }

    public List<HealthSample> getHealthHistory() {
        synchronized (healthHistory) {
            return new ArrayList<>(healthHistory);
        }
    }

    /**
     * Applies one successful TCP health check.
     *
     * @return a transition when the state changed, otherwise {@code null}
     */
    public HealthTransition onHealthCheckSuccess(long nowEpochMs, long latencyMs, int recoveryThreshold) {
        synchronized (stateLock) {
            if (state == BackendState.DISABLED) {
                return null;
            }
            healthCheckSuccesses.increment();
            consecutiveHealthFailures.set(0);
            consecutiveHealthSuccesses.incrementAndGet();
            lastHealthCheckEpochMs = nowEpochMs;
            lastHealthCheckLatencyMs = Math.max(0, latencyMs);
            addHistory(new HealthSample(nowEpochMs, true, Math.max(0, latencyMs)));

            if (state == BackendState.UNHEALTHY) {
                state = BackendState.RECOVERING;
                lastStatusChangeEpochMs = nowEpochMs;
                lastFailureReason = null;
                return new HealthTransition(BackendState.UNHEALTHY, BackendState.RECOVERING,
                        "Backend responded to a health check; verifying recovery");
            }
            if (state == BackendState.RECOVERING) {
                int threshold = Math.max(1, recoveryThreshold);
                if (consecutiveHealthSuccesses.get() >= threshold) {
                    state = BackendState.HEALTHY;
                    healthySinceEpochMs = nowEpochMs;
                    lastStatusChangeEpochMs = nowEpochMs;
                    consecutiveHealthSuccesses.set(0);
                    return new HealthTransition(BackendState.RECOVERING, BackendState.HEALTHY,
                            "Recovery threshold reached");
                }
            }
            return null;
        }
    }

    /**
     * Applies one failed TCP health check (connection refused, timeout, DNS error...).
     *
     * @return a transition when the state changed, otherwise {@code null}
     */
    public HealthTransition onHealthCheckFailure(long nowEpochMs, long latencyMs, String reason,
                                                 int failureThreshold) {
        synchronized (stateLock) {
            if (state == BackendState.DISABLED) {
                return null;
            }
            healthCheckFailures.increment();
            consecutiveHealthSuccesses.set(0);
            int failures = consecutiveHealthFailures.incrementAndGet();
            lastHealthCheckEpochMs = nowEpochMs;
            lastHealthCheckLatencyMs = Math.max(0, latencyMs);
            lastFailureReason = reason;
            addHistory(new HealthSample(nowEpochMs, false, Math.max(0, latencyMs)));

            if (state == BackendState.HEALTHY && failures >= Math.max(1, failureThreshold)) {
                accumulateHealthyTime(nowEpochMs);
                state = BackendState.UNHEALTHY;
                lastStatusChangeEpochMs = nowEpochMs;
                resetRecentLatency();
                return new HealthTransition(BackendState.HEALTHY, BackendState.UNHEALTHY,
                        "Failed " + failures + " consecutive health checks: " + reason);
            }
            if (state == BackendState.RECOVERING) {
                state = BackendState.UNHEALTHY;
                lastStatusChangeEpochMs = nowEpochMs;
                return new HealthTransition(BackendState.RECOVERING, BackendState.UNHEALTHY,
                        "Recovery interrupted by a failed health check: " + reason);
            }
            return null;
        }
    }

    private void addHistory(HealthSample sample) {
        synchronized (healthHistory) {
            healthHistory.addLast(sample);
            while (healthHistory.size() > healthHistoryCapacity) {
                healthHistory.removeFirst();
            }
        }
    }

    // ------------------------------------------------------------------
    // Administrative enable / disable
    // ------------------------------------------------------------------

    /**
     * Enables or disables the backend. Enabling does not immediately route traffic:
     * the backend enters RECOVERING and must pass the recovery threshold.
     *
     * @return a transition, or {@code null} if nothing changed
     */
    public HealthTransition setEnabled(boolean newEnabled, long nowEpochMs) {
        synchronized (stateLock) {
            if (newEnabled == enabled) {
                return null;
            }
            enabled = newEnabled;
            lastStatusChangeEpochMs = nowEpochMs;
            if (!newEnabled) {
                BackendState previous = state;
                if (state == BackendState.HEALTHY) {
                    accumulateHealthyTime(nowEpochMs);
                }
                state = BackendState.DISABLED;
                consecutiveHealthFailures.set(0);
                consecutiveHealthSuccesses.set(0);
                resetRecentLatency();
                return new HealthTransition(previous, BackendState.DISABLED, "Disabled by administrator");
            }
            state = BackendState.RECOVERING;
            consecutiveHealthFailures.set(0);
            consecutiveHealthSuccesses.set(0);
            lastFailureReason = null;
            return new HealthTransition(BackendState.DISABLED, BackendState.RECOVERING,
                    "Enabled by administrator; awaiting recovery threshold");
        }
    }

    private void accumulateHealthyTime(long nowEpochMs) {
        if (state == BackendState.HEALTHY && healthySinceEpochMs > 0) {
            accumulatedHealthyMillis += Math.max(0, nowEpochMs - healthySinceEpochMs);
            healthySinceEpochMs = 0;
        }
    }

    /** Total milliseconds this backend has spent in HEALTHY state. */
    public long getUptimeMillis(long nowEpochMs) {
        synchronized (stateLock) {
            long total = accumulatedHealthyMillis;
            if (state == BackendState.HEALTHY && healthySinceEpochMs > 0) {
                total += Math.max(0, nowEpochMs - healthySinceEpochMs);
            }
            return total;
        }
    }
}
