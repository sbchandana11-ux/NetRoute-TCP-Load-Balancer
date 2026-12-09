package com.netroute.balancing;

import com.netroute.model.BackendServer;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Cycles through eligible backends: A, B, C, A, B, C...
 *
 * <p>The counter is an {@link AtomicInteger} and the index is computed with
 * {@link Math#floorMod(int, int)}, so concurrent selections never produce an
 * invalid index and overflow is handled. Because the candidate list is rebuilt
 * from the registry on every selection, unhealthy/disabled/removed backends are
 * skipped automatically.</p>
 */
public class RoundRobinStrategy implements LoadBalancingStrategy {

    private final AtomicInteger counter = new AtomicInteger();

    @Override
    public AlgorithmType type() {
        return AlgorithmType.ROUND_ROBIN;
    }

    @Override
    public BackendServer select(List<BackendServer> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        int index = Math.floorMod(counter.getAndIncrement(), candidates.size());
        return candidates.get(index);
    }
}
