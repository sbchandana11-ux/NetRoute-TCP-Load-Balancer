package com.netroute.balancing;

import com.netroute.model.BackendServer;
import com.netroute.model.BackendState;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LeastConnectionsStrategyTest {

    private BackendServer backend(String id) {
        return new BackendServer(id, id, "127.0.0.1", 9000, 1, true, BackendState.HEALTHY, 20);
    }

    private void load(BackendServer backend, int connections) {
        for (int i = 0; i < connections; i++) {
            backend.recordConnectionOpened();
        }
    }

    @Test
    void selectsTheBackendWithFewestActiveConnections() {
        BackendServer a = backend("a");
        BackendServer b = backend("b");
        BackendServer c = backend("c");
        load(a, 8);
        load(b, 3);
        load(c, 5);

        assertEquals("b", new LeastConnectionsStrategy().select(List.of(a, b, c)).getId());
    }

    @Test
    void breaksTiesRoundRobin() {
        BackendServer a = backend("a");
        BackendServer b = backend("b");
        BackendServer c = backend("c");
        load(a, 4);
        load(b, 2);
        load(c, 2);

        LeastConnectionsStrategy strategy = new LeastConnectionsStrategy();
        assertEquals("b", strategy.select(List.of(a, b, c)).getId());
        assertEquals("c", strategy.select(List.of(a, b, c)).getId());
        assertEquals("b", strategy.select(List.of(a, b, c)).getId());
    }

    @Test
    void ignoresBackendsThatAreNotInTheEligibleList() {
        BackendServer a = backend("a");
        BackendServer b = backend("b");
        load(a, 0);
        load(b, 50);
        // The caller (registry) already removed unhealthy backends; strategy must only use its list.
        assertEquals("b", new LeastConnectionsStrategy().select(List.of(b)).getId());
        assertNull(new LeastConnectionsStrategy().select(List.of()));
    }

    @Test
    void countsNeverGoNegative() {
        BackendServer a = backend("a");
        a.recordConnectionClosed();
        a.recordConnectionClosed();
        assertEquals(0, a.getActiveConnections());
        load(a, 1);
        a.recordConnectionClosed();
        a.recordConnectionClosed();
        assertEquals(0, a.getActiveConnections());
        assertTrue(a.getTotalConnections() >= 1);
    }
}
