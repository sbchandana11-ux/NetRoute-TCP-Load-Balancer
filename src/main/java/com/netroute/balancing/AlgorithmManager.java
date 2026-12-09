package com.netroute.balancing;

import com.netroute.config.NetRouteProperties;
import com.netroute.events.EventLog;
import com.netroute.events.EventType;
import com.netroute.model.BackendServer;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Holds the active balancing algorithm. Switching is atomic: each new connection
 * reads {@link #currentAlgorithm} once and uses the matching strategy.
 */
@Component
public class AlgorithmManager {

    private final Map<AlgorithmType, LoadBalancingStrategy> strategies = new EnumMap<>(AlgorithmType.class);
    private final EventLog eventLog;
    private volatile AlgorithmType currentAlgorithm;

    public AlgorithmManager(NetRouteProperties properties, EventLog eventLog) {
        this.eventLog = eventLog;
        NetRouteProperties.Adaptive adaptive = properties.getBalancing().getAdaptive();
        strategies.put(AlgorithmType.ROUND_ROBIN, new RoundRobinStrategy());
        strategies.put(AlgorithmType.LEAST_CONNECTIONS, new LeastConnectionsStrategy());
        strategies.put(AlgorithmType.ADAPTIVE, new AdaptiveStrategy(
                adaptive.getConnectionWeight(),
                adaptive.getLatencyWeight(),
                adaptive.getLatencyBaselineMs(),
                adaptive.getHealthPenalty()));
        this.currentAlgorithm = properties.getBalancing().getAlgorithm();
    }

    public AlgorithmType getCurrentAlgorithm() {
        return currentAlgorithm;
    }

    public LoadBalancingStrategy getCurrentStrategy() {
        return strategies.get(currentAlgorithm);
    }

    /** Selects a backend using the algorithm that is active at this instant. */
    public BackendServer select(List<BackendServer> candidates) {
        return getCurrentStrategy().select(candidates);
    }

    /** Changes the algorithm. Returns the previous one. */
    public synchronized AlgorithmType setAlgorithm(AlgorithmType type) {
        if (type == null) {
            throw new IllegalArgumentException("Algorithm is required");
        }
        AlgorithmType previous = currentAlgorithm;
        if (previous == type) {
            return previous;
        }
        currentAlgorithm = type;
        eventLog.info(EventType.ALGORITHM_CHANGED, null, null,
                "Algorithm changed from " + previous.getDisplayName() + " to " + type.getDisplayName());
        return previous;
    }

    public Map<AlgorithmType, LoadBalancingStrategy> getStrategies() {
        return Map.copyOf(strategies);
    }
}
