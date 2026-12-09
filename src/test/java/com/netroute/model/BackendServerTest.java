package com.netroute.model;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackendServerTest {

    private BackendServer backend() {
        return new BackendServer("a", "Backend-A", "127.0.0.1", 9001, 1, true,
                BackendState.HEALTHY, 50);
    }

    @Test
    void failureThresholdMarksBackendUnhealthy() {
        BackendServer backend = backend();
        long now = System.currentTimeMillis();

        assertNull(backend.onHealthCheckFailure(now, 5, "Connection refused", 3));
        assertNull(backend.onHealthCheckFailure(now, 5, "Connection refused", 3));
        HealthTransition transition = backend.onHealthCheckFailure(now, 5, "Connection refused", 3);

        assertNotNull(transition);
        assertEquals(BackendState.HEALTHY, transition.previous());
        assertEquals(BackendState.UNHEALTHY, transition.current());
        assertEquals(BackendState.UNHEALTHY, backend.getState());
        assertFalse(backend.isEligible());
        assertEquals(3, backend.getConsecutiveHealthFailures());
        assertEquals("Connection refused", backend.getLastFailureReason());
    }

    @Test
    void recoveryRequiresConfiguredNumberOfSuccesses() {
        BackendServer backend = backend();
        long now = System.currentTimeMillis();
        for (int i = 0; i < 3; i++) {
            backend.onHealthCheckFailure(now, 5, "refused", 3);
        }

        HealthTransition first = backend.onHealthCheckSuccess(now + 100, 2, 2);
        assertNotNull(first);
        assertEquals(BackendState.RECOVERING, first.current());
        assertEquals(BackendState.RECOVERING, backend.getState());
        assertFalse(backend.isEligible());

        HealthTransition second = backend.onHealthCheckSuccess(now + 200, 2, 2);
        assertNotNull(second);
        assertEquals(BackendState.HEALTHY, second.current());
        assertTrue(backend.isEligible());
        assertEquals(2, backend.getHealthCheckSuccesses());
    }

    @Test
    void failedCheckDuringRecoveryReturnsToUnhealthy() {
        BackendServer backend = backend();
        long now = System.currentTimeMillis();
        for (int i = 0; i < 3; i++) {
            backend.onHealthCheckFailure(now, 5, "refused", 3);
        }
        backend.onHealthCheckSuccess(now + 100, 2, 2);
        assertEquals(BackendState.RECOVERING, backend.getState());

        HealthTransition interrupted = backend.onHealthCheckFailure(now + 200, 5, "timeout", 3);
        assertNotNull(interrupted);
        assertEquals(BackendState.RECOVERING, interrupted.previous());
        assertEquals(BackendState.UNHEALTHY, interrupted.current());
        assertEquals(BackendState.UNHEALTHY, backend.getState());
    }

    @Test
    void disabledBackendIgnoresHealthChecksAndIsNotEligible() {
        BackendServer backend = backend();
        long now = System.currentTimeMillis();
        HealthTransition disabled = backend.setEnabled(false, now);
        assertNotNull(disabled);
        assertEquals(BackendState.DISABLED, backend.getState());
        assertFalse(backend.isEligible());

        assertNull(backend.onHealthCheckSuccess(now + 100, 1, 2));
        assertNull(backend.onHealthCheckFailure(now + 200, 5, "refused", 1));
        assertEquals(BackendState.DISABLED, backend.getState());
        assertEquals(0, backend.getHealthCheckSuccesses());
        assertEquals(0, backend.getHealthCheckFailures());

        HealthTransition enabled = backend.setEnabled(true, now + 300);
        assertNotNull(enabled);
        assertEquals(BackendState.RECOVERING, backend.getState());
        assertFalse(backend.isEligible());
        backend.onHealthCheckSuccess(now + 400, 1, 2);
        backend.onHealthCheckSuccess(now + 500, 1, 2);
        assertEquals(BackendState.HEALTHY, backend.getState());
        assertTrue(backend.isEligible());
    }

    @Test
    void connectionCountersNeverGoNegative() {
        BackendServer backend = backend();
        backend.recordConnectionClosed();
        assertEquals(0, backend.getActiveConnections());

        backend.recordConnectionOpened();
        backend.recordConnectionOpened();
        assertEquals(2, backend.getActiveConnections());
        assertEquals(2, backend.getTotalConnections());

        backend.recordConnectionClosed();
        backend.recordConnectionClosed();
        backend.recordConnectionClosed();
        assertEquals(0, backend.getActiveConnections());
        assertEquals(2, backend.getTotalConnections());
    }

    @Test
    void latencyMetricsUseActualSamples() {
        BackendServer backend = backend();
        backend.recordResponseLatencyMicros(1_000);
        backend.recordResponseLatencyMicros(3_000);

        assertEquals(2, backend.getResponseSamples());
        assertEquals(2.0, backend.getAverageResponseTimeMs(), 1e-9);
        assertEquals(1.0, backend.getMinResponseTimeMs(), 1e-9);
        assertEquals(3.0, backend.getMaxResponseTimeMs(), 1e-9);
        assertEquals(1.4, backend.getRecentResponseTimeMs(), 1e-9);
        assertEquals(1.4, backend.getEffectiveLatencyMs(), 1e-9);
    }

    @Test
    void recoveryDiscardsStaleLatencyAndStartsAFreshEwma() {
        BackendServer backend = backend();
        backend.recordResponseLatencyMicros(50_000); // 50 ms before the failure
        assertEquals(50.0, backend.getEffectiveLatencyMs(), 1e-9);

        long now = System.currentTimeMillis();
        for (int i = 0; i < 3; i++) {
            backend.onHealthCheckFailure(now + i, 5, "refused", 3);
        }
        // The stale 50 ms sample is gone; the failed check's 5 ms is the fallback.
        assertEquals(0.0, backend.getRecentResponseTimeMs(), 1e-9);
        assertEquals(5.0, backend.getEffectiveLatencyMs(), 1e-9);

        backend.onHealthCheckSuccess(now + 10, 2, 2);
        backend.onHealthCheckSuccess(now + 20, 2, 2);
        assertEquals(BackendState.HEALTHY, backend.getState());
        assertEquals(2.0, backend.getEffectiveLatencyMs(), 1e-9);

        // The first post-recovery request becomes the new EWMA, not a dilution of old data.
        backend.recordResponseLatencyMicros(1_000);
        assertEquals(1.0, backend.getRecentResponseTimeMs(), 1e-9);
        assertEquals(1.0, backend.getEffectiveLatencyMs(), 1e-9);
    }

    @Test
    void availabilityIsDerivedFromHealthChecks() {
        BackendServer backend = backend();
        assertNull(backend.getAvailabilityPercent());

        long now = System.currentTimeMillis();
        backend.onHealthCheckSuccess(now, 1, 2);
        backend.onHealthCheckFailure(now + 100, 5, "refused", 10);
        assertEquals(50.0, backend.getAvailabilityPercent(), 1e-9);
    }

    @Test
    void healthHistoryIsBounded() {
        BackendServer backend = new BackendServer("a", "A", "127.0.0.1", 9001, 1, true,
                BackendState.HEALTHY, 10);
        long now = System.currentTimeMillis();
        for (int i = 0; i < 25; i++) {
            backend.onHealthCheckSuccess(now + i, 1, 2);
        }
        List<HealthSample> history = backend.getHealthHistory();
        assertEquals(10, history.size());
        assertEquals(now + 24, history.get(history.size() - 1).timestampEpochMs());
    }

    @Test
    void uptimeTracksTimeInHealthyState() {
        BackendServer backend = backend();
        long now = System.currentTimeMillis();
        assertTrue(backend.getUptimeMillis(now + 1_000) >= 1_000);
    }
}
