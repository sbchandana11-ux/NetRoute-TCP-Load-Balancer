package com.netroute.config;

import com.netroute.balancing.AlgorithmType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.util.ArrayList;
import java.util.List;

/**
 * Central configuration for NetRoute, bound from {@code application.yml} under the
 * {@code netroute} prefix.
 *
 * <p>Every value has a safe default so the application starts with no external
 * configuration file.</p>
 */
@Validated
@ConfigurationProperties(prefix = "netroute")
public class NetRouteProperties {

    @Valid
    private Proxy proxy = new Proxy();

    @Valid
    private Health health = new Health();

    @Valid
    private Balancing balancing = new Balancing();

    @Valid
    private List<BackendDefinition> backends = new ArrayList<>();

    public Proxy getProxy() {
        return proxy;
    }

    public void setProxy(Proxy proxy) {
        this.proxy = proxy;
    }

    public Health getHealth() {
        return health;
    }

    public void setHealth(Health health) {
        this.health = health;
    }

    public Balancing getBalancing() {
        return balancing;
    }

    public void setBalancing(Balancing balancing) {
        this.balancing = balancing;
    }

    public List<BackendDefinition> getBackends() {
        return backends;
    }

    public void setBackends(List<BackendDefinition> backends) {
        this.backends = backends;
    }

    /** TCP proxy / listener settings. */
    public static class Proxy {

        /** Port NetRoute listens on for client TCP connections. 0 = ephemeral (tests). */
        @Min(0)
        @Max(65535)
        private int port = 7000;

        /** Timeout for establishing a TCP connection to a backend. */
        @Min(100)
        private int connectTimeoutMs = 2000;

        /** Socket read timeout for client connections. 0 disables the idle timeout. */
        @Min(0)
        private int clientIdleTimeoutMs = 0;

        /** Number of threads that accept and prepare client connections. */
        @Min(1)
        @Max(2000)
        private int clientThreads = 100;

        /** Queue size for accepted client connections. */
        @Min(1)
        private int clientQueueCapacity = 300;

        /** Number of threads used for the two forwarding directions of every connection. */
        @Min(2)
        @Max(4000)
        private int relayThreads = 400;

        /** Queue size for forwarding tasks. */
        @Min(1)
        private int relayQueueCapacity = 1000;

        /** Hard cap on simultaneously proxied connections. */
        @Min(1)
        private int maxConcurrentConnections = 200;

        /** How long shutdown waits for existing connections to finish. */
        @Min(0)
        private long shutdownGraceMs = 5000;

        /** Size of the byte buffer used while forwarding data. */
        @Min(512)
        @Max(65536)
        private int bufferSize = 8192;

        /**
         * Enables message/RTT observation for the newline-delimited demo protocol.
         * Data is always forwarded byte-for-byte; this only records metrics.
         */
        private boolean messageTrackingEnabled = true;

        public int getPort() {
            return port;
        }

        public void setPort(int port) {
            this.port = port;
        }

        public int getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(int connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public int getClientIdleTimeoutMs() {
            return clientIdleTimeoutMs;
        }

        public void setClientIdleTimeoutMs(int clientIdleTimeoutMs) {
            this.clientIdleTimeoutMs = clientIdleTimeoutMs;
        }

        public int getClientThreads() {
            return clientThreads;
        }

        public void setClientThreads(int clientThreads) {
            this.clientThreads = clientThreads;
        }

        public int getClientQueueCapacity() {
            return clientQueueCapacity;
        }

        public void setClientQueueCapacity(int clientQueueCapacity) {
            this.clientQueueCapacity = clientQueueCapacity;
        }

        public int getRelayThreads() {
            return relayThreads;
        }

        public void setRelayThreads(int relayThreads) {
            this.relayThreads = relayThreads;
        }

        public int getRelayQueueCapacity() {
            return relayQueueCapacity;
        }

        public void setRelayQueueCapacity(int relayQueueCapacity) {
            this.relayQueueCapacity = relayQueueCapacity;
        }

        public int getMaxConcurrentConnections() {
            return maxConcurrentConnections;
        }

        public void setMaxConcurrentConnections(int maxConcurrentConnections) {
            this.maxConcurrentConnections = maxConcurrentConnections;
        }

        public long getShutdownGraceMs() {
            return shutdownGraceMs;
        }

        public void setShutdownGraceMs(long shutdownGraceMs) {
            this.shutdownGraceMs = shutdownGraceMs;
        }

        public int getBufferSize() {
            return bufferSize;
        }

        public void setBufferSize(int bufferSize) {
            this.bufferSize = bufferSize;
        }

        public boolean isMessageTrackingEnabled() {
            return messageTrackingEnabled;
        }

        public void setMessageTrackingEnabled(boolean messageTrackingEnabled) {
            this.messageTrackingEnabled = messageTrackingEnabled;
        }

        /**
         * Each proxied connection needs two relay threads (one per direction).
         * Keeping this invariant prevents queued connections from stalling.
         */
        @jakarta.validation.constraints.AssertTrue(
                message = "relay-threads must be at least 2 x max-concurrent-connections")
        public boolean isRelayCapacitySufficient() {
            return relayThreads >= maxConcurrentConnections * 2;
        }
    }

    /** Health-check thresholds and timing. */
    public static class Health {

        @Min(200)
        private long intervalMs = 3000;

        @Min(50)
        private int timeoutMs = 1000;

        /** Consecutive failed checks before a backend becomes UNHEALTHY. */
        @Min(1)
        private int failureThreshold = 3;

        /** Consecutive successful checks before a recovering backend becomes HEALTHY. */
        @Min(1)
        private int recoveryThreshold = 2;

        @Min(1)
        @Max(32)
        private int threads = 4;

        /** Number of samples kept per backend for the dashboard chart. */
        @Min(10)
        @Max(1000)
        private int historySize = 120;

        public long getIntervalMs() {
            return intervalMs;
        }

        public void setIntervalMs(long intervalMs) {
            this.intervalMs = intervalMs;
        }

        public int getTimeoutMs() {
            return timeoutMs;
        }

        public void setTimeoutMs(int timeoutMs) {
            this.timeoutMs = timeoutMs;
        }

        public int getFailureThreshold() {
            return failureThreshold;
        }

        public void setFailureThreshold(int failureThreshold) {
            this.failureThreshold = failureThreshold;
        }

        public int getRecoveryThreshold() {
            return recoveryThreshold;
        }

        public void setRecoveryThreshold(int recoveryThreshold) {
            this.recoveryThreshold = recoveryThreshold;
        }

        public int getThreads() {
            return threads;
        }

        public void setThreads(int threads) {
            this.threads = threads;
        }

        public int getHistorySize() {
            return historySize;
        }

        public void setHistorySize(int historySize) {
            this.historySize = historySize;
        }
    }

    /** Default balancing algorithm and adaptive-algorithm weights. */
    public static class Balancing {

        @NotNull
        private AlgorithmType algorithm = AlgorithmType.ADAPTIVE;

        @Valid
        private Adaptive adaptive = new Adaptive();

        public AlgorithmType getAlgorithm() {
            return algorithm;
        }

        public void setAlgorithm(AlgorithmType algorithm) {
            this.algorithm = algorithm;
        }

        public Adaptive getAdaptive() {
            return adaptive;
        }

        public void setAdaptive(Adaptive adaptive) {
            this.adaptive = adaptive;
        }
    }

    /** Weights for the documented adaptive scoring formula. */
    public static class Adaptive {

        @DecimalMin("0.0")
        private double connectionWeight = 1.0;

        @DecimalMin("0.0")
        private double latencyWeight = 1.0;

        /** Latency (ms) that represents one unit of score. */
        @DecimalMin("0.1")
        private double latencyBaselineMs = 10.0;

        /** Score added to a backend that is not HEALTHY (defensive only). */
        @DecimalMin("0.0")
        private double healthPenalty = 100.0;

        public double getConnectionWeight() {
            return connectionWeight;
        }

        public void setConnectionWeight(double connectionWeight) {
            this.connectionWeight = connectionWeight;
        }

        public double getLatencyWeight() {
            return latencyWeight;
        }

        public void setLatencyWeight(double latencyWeight) {
            this.latencyWeight = latencyWeight;
        }

        public double getLatencyBaselineMs() {
            return latencyBaselineMs;
        }

        public void setLatencyBaselineMs(double latencyBaselineMs) {
            this.latencyBaselineMs = latencyBaselineMs;
        }

        public double getHealthPenalty() {
            return healthPenalty;
        }

        public void setHealthPenalty(double healthPenalty) {
            this.healthPenalty = healthPenalty;
        }
    }

    /** A backend declared in configuration. */
    public static class BackendDefinition {

        @NotBlank
        @Pattern(regexp = "[A-Za-z0-9_-]{1,40}", message = "must contain only letters, digits, '_' or '-' (max 40)")
        private String id;

        @NotBlank
        private String name;

        @NotBlank
        private String host = "localhost";

        @Min(1)
        @Max(65535)
        private int port;

        @Min(1)
        @Max(1000)
        private int weight = 1;

        private boolean enabled = true;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getHost() {
            return host;
        }

        public void setHost(String host) {
            this.host = host;
        }

        public int getPort() {
            return port;
        }

        public void setPort(int port) {
            this.port = port;
        }

        public int getWeight() {
            return weight;
        }

        public void setWeight(int weight) {
            this.weight = weight;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }
}
