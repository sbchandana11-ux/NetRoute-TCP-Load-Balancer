package com.netroute.balancing;

import com.netroute.model.BackendServer;

import java.util.List;

/** Selects one backend from the list of currently eligible backends. */
public interface LoadBalancingStrategy {

    AlgorithmType type();

    /**
     * @param candidates non-empty list of HEALTHY, enabled backends in stable order
     * @return the selected backend, or {@code null} if the list is empty
     */
    BackendServer select(List<BackendServer> candidates);
}
