package com.netroute.balancing;

import com.netroute.model.BackendServer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Chooses the eligible backend with the fewest active proxied connections.
 * Ties are broken deterministically with a rotating counter (round robin among ties).
 */
public class LeastConnectionsStrategy implements LoadBalancingStrategy {

    private final AtomicInteger tieBreaker = new AtomicInteger();

    @Override
    public AlgorithmType type() {
        return AlgorithmType.LEAST_CONNECTIONS;
    }

    @Override
    public BackendServer select(List<BackendServer> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        int minimum = Integer.MAX_VALUE;
        for (BackendServer backend : candidates) {
            minimum = Math.min(minimum, backend.getActiveConnections());
        }
        List<BackendServer> tied = new ArrayList<>();
        for (BackendServer backend : candidates) {
            if (backend.getActiveConnections() == minimum) {
                tied.add(backend);
            }
        }
        int index = Math.floorMod(tieBreaker.getAndIncrement(), tied.size());
        return tied.get(index);
    }
}
