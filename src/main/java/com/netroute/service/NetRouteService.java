package com.netroute.service;

import com.netroute.api.dto.ApiModels;
import com.netroute.backend.BackendNotFoundException;
import com.netroute.backend.BackendRegistry;
import com.netroute.balancing.AlgorithmManager;
import com.netroute.balancing.AlgorithmType;
import com.netroute.config.NetRouteProperties;
import com.netroute.events.EventLog;
import com.netroute.health.HealthMonitor;
import com.netroute.metrics.ConnectionTracker;
import com.netroute.metrics.MetricsCollector;
import com.netroute.model.BackendServer;
import com.netroute.model.BackendState;
import com.netroute.model.HealthSample;
import com.netroute.proxy.TcpProxyServer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Application facade. Controllers stay thin; all state aggregation and mutation
 * happens here so the dashboard and REST API always see the same live state.
 */
@Service
public class NetRouteService {

    private final NetRouteProperties properties;
    private final BackendRegistry registry;
    private final AlgorithmManager algorithmManager;
    private final MetricsCollector metrics;
    private final ConnectionTracker connectionTracker;
    private final TcpProxyServer proxyServer;
    private final HealthMonitor healthMonitor;
    private final EventLog eventLog;
    private final int dashboardPort;

    public NetRouteService(NetRouteProperties properties,
                           BackendRegistry registry,
                           AlgorithmManager algorithmManager,
                           MetricsCollector metrics,
                           ConnectionTracker connectionTracker,
                           TcpProxyServer proxyServer,
                           HealthMonitor healthMonitor,
                           EventLog eventLog,
                           @Value("${server.port:8080}") int dashboardPort) {
        this.properties = properties;
        this.registry = registry;
        this.algorithmManager = algorithmManager;
        this.metrics = metrics;
        this.connectionTracker = connectionTracker;
        this.proxyServer = proxyServer;
        this.healthMonitor = healthMonitor;
        this.eventLog = eventLog;
        this.dashboardPort = dashboardPort;
    }

    // ------------------------------------------------------------------
    // Overview
    // ------------------------------------------------------------------

    public ApiModels.Overview overview() {
        int healthy = 0;
        for (BackendServer backend : registry.getAll()) {
            if (backend.getState() == BackendState.HEALTHY) {
                healthy++;
            }
        }
        String status;
        if (!proxyServer.isRunning()) {
            status = "STOPPED";
        } else if (healthy == 0) {
            status = "DEGRADED";
        } else {
            status = "RUNNING";
        }
        return new ApiModels.Overview(
                status,
                proxyServer.isRunning(),
                proxyServer.getBoundPort(),
                dashboardPort,
                algorithmManager.getCurrentAlgorithm().name(),
                algorithmManager.getCurrentAlgorithm().getDisplayName(),
                metrics.getUptimeSeconds(),
                metrics.getStartedAtEpochMs(),
                metrics.getTotalConnections(),
                metrics.getActiveConnections(),
                metrics.getSuccessfulConnections(),
                metrics.getFailedConnections(),
                metrics.getRejectedConnections(),
                metrics.getCompletedConnections(),
                metrics.getFailoverCount(),
                metrics.getBackendFailureCount(),
                metrics.getErrorCount(),
                metrics.getClientMessages(),
                metrics.getBackendMessages(),
                metrics.getBytesToBackend(),
                metrics.getBytesToClient(),
                registry.size(),
                healthy,
                metrics.getAverageConnectionDurationMs(),
                metrics.getMaxConnectionDurationMs(),
                properties.getHealth().getIntervalMs(),
                properties.getHealth().getTimeoutMs(),
                properties.getHealth().getFailureThreshold(),
                properties.getHealth().getRecoveryThreshold(),
                properties.getProxy().getMaxConcurrentConnections());
    }

    // ------------------------------------------------------------------
    // Backends
    // ------------------------------------------------------------------

    public List<ApiModels.BackendView> backends() {
        List<ApiModels.BackendView> views = new ArrayList<>();
        for (BackendServer backend : registry.getAll()) {
            views.add(toView(backend));
        }
        return views;
    }

    public ApiModels.BackendView backend(String id) {
        return toView(registry.get(id));
    }

    public ApiModels.BackendView addBackend(ApiModels.CreateBackendRequest request) {
        int weight = request.weight() == null ? 1 : request.weight();
        boolean enabled = request.enabled() == null || request.enabled();
        BackendServer backend = new BackendServer(
                request.id().trim(),
                request.name().trim(),
                request.host().trim(),
                request.port(),
                weight,
                enabled,
                BackendState.RECOVERING,
                properties.getHealth().getHistorySize());
        registry.add(backend);
        if (enabled) {
            healthMonitor.checkNow(backend);
        }
        return toView(backend);
    }

    public void removeBackend(String id) {
        registry.remove(id);
    }

    public ApiModels.BackendView setBackendEnabled(String id, boolean enabled) {
        registry.setEnabled(id, enabled);
        BackendServer backend = registry.get(id);
        if (enabled) {
            healthMonitor.checkNow(backend);
        }
        return toView(backend);
    }

    public ApiModels.BackendView toView(BackendServer backend) {
        long now = System.currentTimeMillis();
        return new ApiModels.BackendView(
                backend.getId(),
                backend.getName(),
                backend.getHost(),
                backend.getPort(),
                backend.getAddress(),
                backend.getWeight(),
                backend.isEnabled(),
                backend.getState().name(),
                backend.isEligible(),
                backend.getActiveConnections(),
                backend.getTotalConnections(),
                backend.getFailedConnections(),
                backend.getHealthCheckSuccesses(),
                backend.getHealthCheckFailures(),
                backend.getConsecutiveHealthFailures(),
                backend.getConsecutiveHealthSuccesses(),
                backend.getLastHealthCheckEpochMs(),
                backend.getLastHealthCheckLatencyMs(),
                backend.getLastFailureReason(),
                backend.getLastStatusChangeEpochMs(),
                backend.getRegisteredAtEpochMs(),
                backend.getUptimeMillis(now) / 1000,
                backend.getAvailabilityPercent(),
                backend.getAverageResponseTimeMs(),
                backend.getRecentResponseTimeMs(),
                backend.getMinResponseTimeMs(),
                backend.getMaxResponseTimeMs(),
                backend.getResponseSamples(),
                backend.getBytesToBackend(),
                backend.getBytesToClient());
    }

    // ------------------------------------------------------------------
    // Algorithm
    // ------------------------------------------------------------------

    public ApiModels.AlgorithmView algorithm() {
        NetRouteProperties.Adaptive adaptive = properties.getBalancing().getAdaptive();
        List<ApiModels.AlgorithmOption> options = new ArrayList<>();
        for (AlgorithmType type : AlgorithmType.values()) {
            options.add(new ApiModels.AlgorithmOption(type.name(), type.getDisplayName()));
        }
        AlgorithmType current = algorithmManager.getCurrentAlgorithm();
        return new ApiModels.AlgorithmView(
                current.name(),
                current.getDisplayName(),
                options,
                adaptive.getConnectionWeight(),
                adaptive.getLatencyWeight(),
                adaptive.getLatencyBaselineMs(),
                adaptive.getHealthPenalty());
    }

    public ApiModels.AlgorithmView setAlgorithm(AlgorithmType type) {
        algorithmManager.setAlgorithm(type);
        return algorithm();
    }

    // ------------------------------------------------------------------
    // Metrics
    // ------------------------------------------------------------------

    public ApiModels.MetricsView metrics() {
        return new ApiModels.MetricsView(traffic(), connections(), backends(), latency());
    }

    public ApiModels.TrafficView traffic() {
        List<ApiModels.TrafficDistribution> distribution = new ArrayList<>();
        for (BackendServer backend : registry.getAll()) {
            distribution.add(new ApiModels.TrafficDistribution(
                    backend.getId(),
                    backend.getName(),
                    backend.getWeight(),
                    backend.getTotalConnections(),
                    backend.getActiveConnections(),
                    backend.getBytesToBackend(),
                    backend.getBytesToClient()));
        }
        return new ApiModels.TrafficView(
                metrics.getTotalConnections(),
                metrics.getActiveConnections(),
                metrics.getSuccessfulConnections(),
                metrics.getFailedConnections(),
                metrics.getRejectedConnections(),
                metrics.getClientMessages(),
                metrics.getBackendMessages(),
                metrics.getBytesToBackend(),
                metrics.getBytesToClient(),
                distribution);
    }

    public ApiModels.ConnectionsView connections() {
        return new ApiModels.ConnectionsView(
                connectionTracker.getActiveCount(),
                metrics.getCompletedConnections(),
                metrics.getAverageConnectionDurationMs(),
                metrics.getMaxConnectionDurationMs(),
                connectionTracker.activeSnapshots(),
                connectionTracker.recentSnapshots(50));
    }

    public ApiModels.HealthSummary health() {
        int healthy = 0;
        int recovering = 0;
        int unhealthy = 0;
        int disabled = 0;
        List<ApiModels.BackendHealth> backends = new ArrayList<>();
        for (BackendServer backend : registry.getAll()) {
            switch (backend.getState()) {
                case HEALTHY -> healthy++;
                case RECOVERING -> recovering++;
                case UNHEALTHY -> unhealthy++;
                case DISABLED -> disabled++;
            }
            backends.add(new ApiModels.BackendHealth(
                    backend.getId(),
                    backend.getName(),
                    backend.getState().name(),
                    backend.isEnabled(),
                    backend.getLastHealthCheckEpochMs(),
                    backend.getLastHealthCheckLatencyMs(),
                    backend.getConsecutiveHealthFailures(),
                    backend.getConsecutiveHealthSuccesses(),
                    backend.getHealthCheckSuccesses(),
                    backend.getHealthCheckFailures(),
                    backend.getAvailabilityPercent(),
                    backend.getLastFailureReason()));
        }
        String status;
        if (!proxyServer.isRunning()) {
            status = "STOPPED";
        } else if (healthy == 0) {
            status = "DEGRADED";
        } else if (unhealthy > 0 || recovering > 0) {
            status = "PARTIAL";
        } else {
            status = "HEALTHY";
        }
        return new ApiModels.HealthSummary(status, registry.size(), healthy, recovering, unhealthy,
                disabled, backends);
    }

    public ApiModels.HealthHistoryView healthHistory(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        List<ApiModels.BackendHistory> histories = new ArrayList<>();
        for (BackendServer backend : registry.getAll()) {
            List<HealthSample> samples = tail(backend.getHealthHistory(), safeLimit);
            histories.add(new ApiModels.BackendHistory(backend.getId(), backend.getName(), samples));
        }
        return new ApiModels.HealthHistoryView(histories);
    }

    public ApiModels.LatencyView latency() {
        List<ApiModels.BackendLatency> backends = new ArrayList<>();
        for (BackendServer backend : registry.getAll()) {
            List<HealthSample> history = backend.getHealthHistory();
            double healthLatencySum = 0;
            int healthLatencyCount = 0;
            for (HealthSample sample : history) {
                if (sample.success()) {
                    healthLatencySum += sample.latencyMs();
                    healthLatencyCount++;
                }
            }
            double avgHealthLatency = healthLatencyCount == 0 ? 0 : healthLatencySum / healthLatencyCount;
            backends.add(new ApiModels.BackendLatency(
                    backend.getId(),
                    backend.getName(),
                    backend.getAverageResponseTimeMs(),
                    backend.getRecentResponseTimeMs(),
                    backend.getMinResponseTimeMs(),
                    backend.getMaxResponseTimeMs(),
                    backend.getResponseSamples(),
                    avgHealthLatency,
                    tail(history, 60)));
        }
        return new ApiModels.LatencyView(backends);
    }

    private List<HealthSample> tail(List<HealthSample> samples, int limit) {
        if (samples.size() <= limit) {
            return samples;
        }
        return new ArrayList<>(samples.subList(samples.size() - limit, samples.size()));
    }

    public BackendServer requireBackend(String id) {
        BackendServer backend = registry.getAll().stream()
                .filter(b -> b.getId().equals(id))
                .findFirst()
                .orElse(null);
        if (backend == null) {
            throw new BackendNotFoundException("Backend '" + id + "' was not found");
        }
        return backend;
    }

    public EventLog getEventLog() {
        return eventLog;
    }
}
