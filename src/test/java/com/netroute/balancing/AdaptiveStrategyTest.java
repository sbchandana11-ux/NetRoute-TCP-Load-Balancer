package com.netroute.balancing;

import com.netroute.model.BackendServer;
import com.netroute.model.BackendState;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdaptiveStrategyTest {

    private BackendServer backend(String id, int weight) {
        return new BackendServer(id, id, "127.0.0.1", 9000, weight, true, BackendState.HEALTHY, 20);
    }

    private void load(BackendServer backend, int connections) {
        for (int i = 0; i < connections; i++) {
            backend.recordConnectionOpened();
        }
    }

    @Test
    void prefersLowerLatencyWhenLoadIsEqual() {
        BackendServer slow = backend("slow", 1);
        BackendServer fast = backend("fast", 1);
        slow.recordResponseLatencyMicros(50_000);
        fast.recordResponseLatencyMicros(1_000);

        AdaptiveStrategy strategy = new AdaptiveStrategy(1, 1, 10, 100);
        assertEquals("fast", strategy.select(List.of(slow, fast)).getId());
    }

    @Test
    void prefersHigherWeightForEqualLoadAndLatency() {
        BackendServer small = backend("small", 1);
        BackendServer large = backend("large", 10);
        load(small, 5);
        load(large, 5);
        // latencyWeight = 0 isolates the weight-aware connection term.
        AdaptiveStrategy strategy = new AdaptiveStrategy(1, 0, 10, 100);
        assertEquals("large", strategy.select(List.of(small, large)).getId());
    }

    @Test
    void appliesDocumentedScoringFormula() {
        BackendServer backend = backend("a", 2);
        load(backend, 2);
        backend.recordResponseLatencyMicros(10_000); // 10 ms, baseline 10 ms
        AdaptiveStrategy strategy = new AdaptiveStrategy(1, 1, 10, 100);

        // (1 * 2 / 2) + (1 * 10 / 10) + 0 = 2.0
        assertEquals(2.0, strategy.score(backend), 1e-9);
    }

    @Test
    void healthPenaltyKeepsUnhealthyBackendsBehindHealthyOnes() {
        BackendServer healthy = backend("healthy", 1);
        BackendServer unhealthy = new BackendServer("unhealthy", "unhealthy", "127.0.0.1", 9000,
                1, true, BackendState.UNHEALTHY, 20);

        AdaptiveStrategy strategy = new AdaptiveStrategy(1, 1, 10, 100);
        assertEquals("healthy", strategy.select(List.of(healthy, unhealthy)).getId());
        assertTrue(strategy.score(unhealthy) >= 100);
    }

    @Test
    void usesNeutralLatencyWhenNothingHasBeenMeasured() {
        BackendServer a = backend("a", 1);
        BackendServer b = backend("b", 1);
        AdaptiveStrategy strategy = new AdaptiveStrategy(1, 1, 10, 100);
        // Both unmeasured: identical score, deterministic tie-break (round robin).
        assertEquals(1.0, strategy.score(a), 1e-9);
        assertEquals("a", strategy.select(List.of(a, b)).getId());
        assertEquals("b", strategy.select(List.of(a, b)).getId());
    }
}
