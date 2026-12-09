package com.netroute.api.dto;

import com.netroute.balancing.AlgorithmType;
import com.netroute.model.ConnectionSnapshot;
import com.netroute.model.HealthSample;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/** JSON models used by the REST API and dashboard. */
public final class ApiModels {

    private ApiModels() {
    }

    public record Overview(
            String systemStatus,
            boolean proxyRunning,
            int listeningPort,
            int dashboardPort,
            String algorithm,
            String algorithmDisplayName,
            long uptimeSeconds,
            long startedAtEpochMs,
            long totalConnections,
            int activeConnections,
            long successfulConnections,
            long failedConnections,
            long rejectedConnections,
            long completedConnections,
            long failoverCount,
            long backendFailureCount,
            long errorCount,
            long clientMessages,
            long backendMessages,
            long bytesToBackend,
            long bytesToClient,
            int backendCount,
            int healthyBackends,
            double averageConnectionDurationMs,
            long maxConnectionDurationMs,
            long healthCheckIntervalMs,
            int healthCheckTimeoutMs,
            int failureThreshold,
            int recoveryThreshold,
            int maxConcurrentConnections) {
    }

    public record BackendView(
            String id,
            String name,
            String host,
            int port,
            String address,
            int weight,
            boolean enabled,
            String state,
            boolean eligible,
            int activeConnections,
            long totalConnections,
            long failedConnections,
            long healthCheckSuccesses,
            long healthCheckFailures,
            int consecutiveHealthFailures,
            int consecutiveHealthSuccesses,
            long lastHealthCheckEpochMs,
            long lastHealthCheckLatencyMs,
            String lastFailureReason,
            long lastStatusChangeEpochMs,
            long registeredAtEpochMs,
            long uptimeSeconds,
            Double availabilityPercent,
            double averageResponseTimeMs,
            double recentResponseTimeMs,
            double minResponseTimeMs,
            double maxResponseTimeMs,
            long responseSamples,
            long bytesToBackend,
            long bytesToClient) {
    }

    public record CreateBackendRequest(
            @NotBlank
            @Pattern(regexp = "[A-Za-z0-9_-]{1,40}",
                    message = "must contain only letters, digits, '_' or '-' (max 40)")
            String id,
            @NotBlank
            @Size(max = 80)
            String name,
            @NotBlank
            @Pattern(regexp = "[A-Za-z0-9._:\\-\\[\\]]{1,255}", message = "must be a valid hostname or IP address")
            String host,
            @NotNull
            @Min(1)
            @Max(65535)
            Integer port,
            @Min(1)
            @Max(1000)
            Integer weight,
            Boolean enabled) {
    }

    public record AlgorithmView(
            String algorithm,
            String displayName,
            List<AlgorithmOption> available,
            double connectionWeight,
            double latencyWeight,
            double latencyBaselineMs,
            double healthPenalty) {
    }

    public record AlgorithmOption(String value, String label) {
    }

    public record AlgorithmRequest(@NotNull AlgorithmType algorithm) {
    }

    public record TrafficView(
            long totalConnections,
            int activeConnections,
            long successfulConnections,
            long failedConnections,
            long rejectedConnections,
            long clientMessages,
            long backendMessages,
            long bytesToBackend,
            long bytesToClient,
            List<TrafficDistribution> distribution) {
    }

    public record TrafficDistribution(
            String id,
            String name,
            int weight,
            long totalConnections,
            int activeConnections,
            long bytesToBackend,
            long bytesToClient) {
    }

    public record ConnectionsView(
            int activeCount,
            long completedConnections,
            double averageDurationMs,
            long maxDurationMs,
            List<ConnectionSnapshot> active,
            List<ConnectionSnapshot> recent) {
    }

    public record HealthSummary(
            String status,
            int total,
            int healthy,
            int recovering,
            int unhealthy,
            int disabled,
            List<BackendHealth> backends) {
    }

    public record BackendHealth(
            String id,
            String name,
            String state,
            boolean enabled,
            long lastHealthCheckEpochMs,
            long lastHealthCheckLatencyMs,
            int consecutiveFailures,
            int consecutiveSuccesses,
            long healthCheckSuccesses,
            long healthCheckFailures,
            Double availabilityPercent,
            String lastFailureReason) {
    }

    public record HealthHistoryView(List<BackendHistory> backends) {
    }

    public record BackendHistory(String id, String name, List<HealthSample> samples) {
    }

    public record LatencyView(List<BackendLatency> backends) {
    }

    public record BackendLatency(
            String id,
            String name,
            double averageResponseTimeMs,
            double recentResponseTimeMs,
            double minResponseTimeMs,
            double maxResponseTimeMs,
            long responseSamples,
            double averageHealthCheckLatencyMs,
            List<HealthSample> samples) {
    }

    public record MetricsView(
            TrafficView traffic,
            ConnectionsView connections,
            List<BackendView> backends,
            LatencyView latency) {
    }

    public record ErrorView(
            long timestampEpochMs,
            int status,
            String error,
            String message,
            String path) {
    }
}
