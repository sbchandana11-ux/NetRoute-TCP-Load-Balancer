package com.netroute.metrics;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Global, thread-safe counters for the proxy. All values are derived from real
 * socket activity; nothing is estimated or fabricated.
 */
@Component
public class MetricsCollector {

    private final long startedAtEpochMs = System.currentTimeMillis();

    private final LongAdder totalConnections = new LongAdder();
    private final LongAdder successfulConnections = new LongAdder();
    private final LongAdder failedConnections = new LongAdder();
    private final LongAdder rejectedConnections = new LongAdder();
    private final LongAdder completedConnections = new LongAdder();
    private final LongAdder failoverCount = new LongAdder();
    private final LongAdder backendFailureCount = new LongAdder();
    private final LongAdder errorCount = new LongAdder();
    private final LongAdder clientMessages = new LongAdder();
    private final LongAdder backendMessages = new LongAdder();
    private final LongAdder bytesToBackend = new LongAdder();
    private final LongAdder bytesToClient = new LongAdder();

    private final AtomicInteger activeConnections = new AtomicInteger();
    private final LongAdder totalConnectionDurationMs = new LongAdder();
    private final AtomicLong maxConnectionDurationMs = new AtomicLong();

    public long getStartedAtEpochMs() {
        return startedAtEpochMs;
    }

    public long getUptimeSeconds() {
        return Math.max(0, (System.currentTimeMillis() - startedAtEpochMs) / 1000);
    }

    /**
     * Atomically reserves one of at most {@code maxConcurrent} connection slots.
     * The check and the increment happen in a single CAS so concurrent accepts can
     * never overshoot the configured cap. On success the caller owns the slot and
     * must release it with {@link #recordCompleted(long)}.
     *
     * @return true when a slot was reserved, false when the cap is already reached
     */
    public boolean tryReserveConnection(int maxConcurrent) {
        while (true) {
            int current = activeConnections.get();
            if (current >= maxConcurrent) {
                return false;
            }
            if (activeConnections.compareAndSet(current, current + 1)) {
                totalConnections.increment();
                return true;
            }
        }
    }

    /** Releases a reserved slot for a connection that never reached the proxy. */
    public void releaseReservedConnection() {
        activeConnections.updateAndGet(value -> value > 0 ? value - 1 : 0);
    }

    /** Counts a connection rejected before any slot was reserved. */
    public void recordRejectedConnection() {
        totalConnections.increment();
        rejectedConnections.increment();
        failedConnections.increment();
        errorCount.increment();
    }

    public void recordBackendEstablished() {
        successfulConnections.increment();
    }

    public void recordConnectionFailure() {
        failedConnections.increment();
        errorCount.increment();
    }

    public void recordRejected() {
        rejectedConnections.increment();
        failedConnections.increment();
        errorCount.increment();
    }

    /** Must be called exactly once for every accepted connection. */
    public void recordCompleted(long durationMs) {
        completedConnections.increment();
        totalConnectionDurationMs.add(Math.max(0, durationMs));
        maxConnectionDurationMs.accumulateAndGet(Math.max(0, durationMs), Math::max);
        activeConnections.updateAndGet(value -> value > 0 ? value - 1 : 0);
    }

    public void recordError() {
        errorCount.increment();
    }

    public void recordFailover() {
        failoverCount.increment();
    }

    /**
     * Counts one backend health transition to UNHEALTHY. This is a backend-level
     * failure event (one per outage), not a client connection failure and not a
     * per-connection connect-time retry.
     */
    public void recordBackendFailure() {
        backendFailureCount.increment();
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

    public void recordClientMessages(long count) {
        if (count > 0) {
            clientMessages.add(count);
        }
    }

    public void recordBackendMessages(long count) {
        if (count > 0) {
            backendMessages.add(count);
        }
    }

    public long getTotalConnections() {
        return totalConnections.sum();
    }

    public int getActiveConnections() {
        return activeConnections.get();
    }

    public long getSuccessfulConnections() {
        return successfulConnections.sum();
    }

    public long getFailedConnections() {
        return failedConnections.sum();
    }

    public long getRejectedConnections() {
        return rejectedConnections.sum();
    }

    public long getCompletedConnections() {
        return completedConnections.sum();
    }

    public long getFailoverCount() {
        return failoverCount.sum();
    }

    public long getBackendFailureCount() {
        return backendFailureCount.sum();
    }

    public long getErrorCount() {
        return errorCount.sum();
    }

    public long getClientMessages() {
        return clientMessages.sum();
    }

    public long getBackendMessages() {
        return backendMessages.sum();
    }

    public long getBytesToBackend() {
        return bytesToBackend.sum();
    }

    public long getBytesToClient() {
        return bytesToClient.sum();
    }

    public double getAverageConnectionDurationMs() {
        long completed = completedConnections.sum();
        return completed == 0 ? 0 : totalConnectionDurationMs.sum() / (double) completed;
    }

    public long getMaxConnectionDurationMs() {
        return maxConnectionDurationMs.get();
    }
}
