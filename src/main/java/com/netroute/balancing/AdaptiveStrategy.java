package com.netroute.balancing;

import com.netroute.model.BackendServer;
import com.netroute.model.BackendState;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Adaptive load balancing using real metrics.
 *
 * <pre>
 * score = connectionWeight * (activeConnections / weight)
 *       + latencyWeight    * (effectiveLatencyMs / latencyBaselineMs)
 *       + (state == HEALTHY ? 0 : healthPenalty)
 * </pre>
 *
 * <p>The lowest score wins. {@code effectiveLatencyMs} is the recent observed
 * request/response RTT when the demo protocol produced samples, otherwise the
 * latest TCP health-check latency. If no latency has been measured yet, the
 * configured baseline is used (a neutral factor of 1.0) rather than zero, so an
 * unmeasured backend is not artificially favoured. Health penalty is a defensive
 * term: candidates are already filtered to HEALTHY backends before scoring.</p>
 *
 * <p>Ties are broken round-robin so repeated selections are deterministic and
 * evenly spread.</p>
 */
public class AdaptiveStrategy implements LoadBalancingStrategy {

    private final double connectionWeight;
    private final double latencyWeight;
    private final double latencyBaselineMs;
    private final double healthPenalty;
    private final AtomicInteger tieBreaker = new AtomicInteger();

    public AdaptiveStrategy(double connectionWeight, double latencyWeight,
                            double latencyBaselineMs, double healthPenalty) {
        this.connectionWeight = Math.max(0, connectionWeight);
        this.latencyWeight = Math.max(0, latencyWeight);
        this.latencyBaselineMs = Math.max(0.1, latencyBaselineMs);
        this.healthPenalty = Math.max(0, healthPenalty);
    }

    @Override
    public AlgorithmType type() {
        return AlgorithmType.ADAPTIVE;
    }

    /** Computes the documented score for one backend. Exposed for tests and transparency. */
    public double score(BackendServer backend) {
        double connectionTerm = connectionWeight * (backend.getActiveConnections() / (double) backend.getWeight());
        double latency = backend.getEffectiveLatencyMs();
        double normalizedLatency = (latency > 0 ? latency : latencyBaselineMs) / latencyBaselineMs;
        double latencyTerm = latencyWeight * normalizedLatency;
        double penalty = backend.getState() == BackendState.HEALTHY ? 0 : healthPenalty;
        return connectionTerm + latencyTerm + penalty;
    }

    @Override
    public BackendServer select(List<BackendServer> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        double best = Double.MAX_VALUE;
        List<BackendServer> tied = new ArrayList<>();
        for (BackendServer backend : candidates) {
            double score = score(backend);
            if (score < best - 1e-9) {
                best = score;
                tied.clear();
                tied.add(backend);
            } else if (Math.abs(score - best) <= 1e-9) {
                tied.add(backend);
            }
        }
        int index = Math.floorMod(tieBreaker.getAndIncrement(), tied.size());
        return tied.get(index);
    }

    public double getConnectionWeight() {
        return connectionWeight;
    }

    public double getLatencyWeight() {
        return latencyWeight;
    }

    public double getLatencyBaselineMs() {
        return latencyBaselineMs;
    }

    public double getHealthPenalty() {
        return healthPenalty;
    }
}
