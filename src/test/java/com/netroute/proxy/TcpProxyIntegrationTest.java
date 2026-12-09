package com.netroute.proxy;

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
import com.netroute.testutil.TestSupport;
import com.netroute.testutil.TestTcpBackend;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests that use real TCP sockets: real backends, a real proxy
 * listener and real clients. No networking is mocked.
 */
class TcpProxyIntegrationTest {

    private static final Pattern NAME_PATTERN = Pattern.compile("name=([^\\s]+)");

    private final List<TestTcpBackend> testBackends = new ArrayList<>();
    private NetRouteProperties properties;
    private EventLog eventLog;
    private BackendRegistry registry;
    private AlgorithmManager algorithmManager;
    private MetricsCollector metrics;
    private ConnectionTracker tracker;
    private TcpProxyServer proxy;
    private HealthMonitor health;

    @BeforeEach
    void setUp() {
        properties = new NetRouteProperties();
        NetRouteProperties.Proxy proxyProperties = properties.getProxy();
        proxyProperties.setPort(0);
        proxyProperties.setClientThreads(20);
        proxyProperties.setClientQueueCapacity(100);
        proxyProperties.setRelayThreads(100);
        proxyProperties.setRelayQueueCapacity(300);
        proxyProperties.setMaxConcurrentConnections(50);
        proxyProperties.setClientIdleTimeoutMs(5000);
        proxyProperties.setShutdownGraceMs(500);
        proxyProperties.setConnectTimeoutMs(1000);

        NetRouteProperties.Health healthProperties = properties.getHealth();
        healthProperties.setIntervalMs(100);
        healthProperties.setTimeoutMs(200);
        healthProperties.setFailureThreshold(2);
        healthProperties.setRecoveryThreshold(2);
        healthProperties.setHistorySize(50);
        healthProperties.setThreads(2);

        properties.getBalancing().setAlgorithm(AlgorithmType.ROUND_ROBIN);

        eventLog = new EventLog();
        registry = new BackendRegistry(properties, eventLog);
        metrics = new MetricsCollector();
        tracker = new ConnectionTracker();
    }

    @AfterEach
    void tearDown() {
        if (health != null) {
            health.stop();
        }
        if (proxy != null) {
            proxy.stop();
        }
        for (TestTcpBackend backend : testBackends) {
            backend.close();
        }
        testBackends.clear();
    }

    private TestTcpBackend addBackend(String id, String name) throws IOException {
        TestTcpBackend testBackend = new TestTcpBackend(name);
        testBackend.start();
        testBackends.add(testBackend);
        registry.add(new BackendServer(id, name, "127.0.0.1", testBackend.getPort(), 1,
                true, BackendState.HEALTHY, 50));
        return testBackend;
    }

    private void startProxy() {
        // Build after the test selected its algorithm.
        algorithmManager = new AlgorithmManager(properties, eventLog);
        proxy = new TcpProxyServer(properties, registry, algorithmManager, metrics, tracker, eventLog);
        health = new HealthMonitor(properties, registry, eventLog, metrics);
        proxy.start();
        health.start();
        assertTrue(proxy.isRunning());
    }

    private String requestInfo() throws IOException {
        return TestSupport.request(proxy.getBoundPort(), "INFO");
    }

    private String nameOf(String response) {
        assertNotNull(response, "Expected a response line from NetRoute");
        Matcher matcher = NAME_PATTERN.matcher(response);
        assertTrue(matcher.find(), () -> "Response did not identify a backend: " + response);
        return matcher.group(1);
    }

    private void setAlgorithm(AlgorithmType type) {
        properties.getBalancing().setAlgorithm(type);
    }

    // ------------------------------------------------------------------
    // Test 1: normal proxied connection
    // ------------------------------------------------------------------

    @Test
    void forwardsTcpDataBidirectionallyAndUpdatesMetrics() throws Exception {
        addBackend("backend-a", "Backend-A");
        startProxy();

        String response = requestInfo();
        assertTrue(response.contains("name=Backend-A"), response);
        assertTrue(response.contains("port="), response);

        TestSupport.await("connection cleanup", Duration.ofSeconds(3),
                () -> metrics.getActiveConnections() == 0);

        assertEquals(1, metrics.getTotalConnections());
        assertEquals(1, metrics.getSuccessfulConnections());
        assertEquals(0, metrics.getFailedConnections());
        assertEquals(1, registry.get("backend-a").getTotalConnections());
        assertEquals(0, registry.get("backend-a").getActiveConnections());
        assertTrue(metrics.getBytesToBackend() > 0);
        assertTrue(metrics.getBytesToClient() > 0);
        assertTrue(metrics.getClientMessages() >= 1);
        assertTrue(metrics.getBackendMessages() >= 1);
    }

    // ------------------------------------------------------------------
    // Test 2: round robin
    // ------------------------------------------------------------------

    @Test
    void roundRobinDistributesConnectionsCyclically() throws Exception {
        addBackend("backend-a", "Backend-A");
        addBackend("backend-b", "Backend-B");
        addBackend("backend-c", "Backend-C");
        startProxy();

        List<String> selected = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            selected.add(nameOf(requestInfo()));
        }

        assertEquals(List.of("Backend-A", "Backend-B", "Backend-C",
                "Backend-A", "Backend-B", "Backend-C"), selected);
        assertEquals(2, registry.get("backend-a").getTotalConnections());
        assertEquals(2, registry.get("backend-b").getTotalConnections());
        assertEquals(2, registry.get("backend-c").getTotalConnections());
    }

    // ------------------------------------------------------------------
    // Test 3: least connections
    // ------------------------------------------------------------------

    @Test
    void leastConnectionsSelectsLowestActiveCount() throws Exception {
        addBackend("backend-a", "Backend-A");
        addBackend("backend-b", "Backend-B");
        setAlgorithm(AlgorithmType.LEAST_CONNECTIONS);
        startProxy();

        // Connections are opened strictly one after another: each INFO response proves
        // the backend's active counter was incremented before the next selection.
        List<TestSupport.HeldConnection> connections = new ArrayList<>();
        try {
            TestSupport.HeldConnection c1 = TestSupport.HeldConnection.open(proxy.getBoundPort());
            connections.add(c1);
            assertEquals("Backend-A", nameOf(c1.send("INFO")));

            TestSupport.HeldConnection c2 = TestSupport.HeldConnection.open(proxy.getBoundPort());
            connections.add(c2);
            assertEquals("Backend-B", nameOf(c2.send("INFO")));

            // A=1, B=1 -> tie broken round robin, so A then B.
            TestSupport.HeldConnection c3 = TestSupport.HeldConnection.open(proxy.getBoundPort());
            connections.add(c3);
            assertEquals("Backend-A", nameOf(c3.send("INFO")));

            TestSupport.HeldConnection c4 = TestSupport.HeldConnection.open(proxy.getBoundPort());
            connections.add(c4);
            assertEquals("Backend-B", nameOf(c4.send("INFO")));

            assertEquals(2, registry.get("backend-a").getActiveConnections());
            assertEquals(2, registry.get("backend-b").getActiveConnections());

            c4.close();
            connections.remove(c4);
            TestSupport.await("B active count to drop", Duration.ofSeconds(3),
                    () -> registry.get("backend-b").getActiveConnections() == 1);

            TestSupport.HeldConnection c5 = TestSupport.HeldConnection.open(proxy.getBoundPort());
            connections.add(c5);
            // A=2, B=1 -> least connections must choose B.
            assertEquals("Backend-B", nameOf(c5.send("INFO")));
        } finally {
            for (TestSupport.HeldConnection connection : connections) {
                connection.close();
            }
        }

        TestSupport.await("all proxied connections to close", Duration.ofSeconds(5),
                () -> metrics.getActiveConnections() == 0);
        assertEquals(0, registry.get("backend-a").getActiveConnections());
        assertEquals(0, registry.get("backend-b").getActiveConnections());
    }

    // ------------------------------------------------------------------
    // Test 4 and 5: failure detection and recovery
    // ------------------------------------------------------------------

    @Test
    void detectsBackendFailureRoutesAroundItAndRecoversAutomatically() throws Exception {
        TestTcpBackend a = addBackend("backend-a", "Backend-A");
        TestTcpBackend b = addBackend("backend-b", "Backend-B");
        addBackend("backend-c", "Backend-C");
        startProxy();

        TestSupport.await("initial health checks", Duration.ofSeconds(3),
                () -> registry.getEligible().size() == 3);

        b.stop();
        TestSupport.await("backend-b to be marked UNHEALTHY", Duration.ofSeconds(5),
                () -> registry.get("backend-b").getState() == BackendState.UNHEALTHY);
        assertFalse(registry.get("backend-b").isEligible());
        assertEquals(1, metrics.getBackendFailureCount(),
                "One health transition to UNHEALTHY must be counted as a backend failure");
        assertEquals(0, metrics.getFailoverCount(),
                "Health-based removal is not a per-connection connect-time retry");

        List<String> duringFailure = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            duringFailure.add(nameOf(requestInfo()));
        }
        assertFalse(duringFailure.contains("Backend-B"),
                () -> "Unhealthy backend received traffic: " + duringFailure);
        assertTrue(duringFailure.contains("Backend-A"));
        assertTrue(duringFailure.contains("Backend-C"));

        b.start();
        TestSupport.await("backend-b to recover to HEALTHY", Duration.ofSeconds(6),
                () -> registry.get("backend-b").getState() == BackendState.HEALTHY);
        assertTrue(registry.get("backend-b").isEligible());

        List<String> afterRecovery = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            afterRecovery.add(nameOf(requestInfo()));
        }
        assertTrue(a.isRunning());
        assertTrue(afterRecovery.contains("Backend-B"),
                () -> "Recovered backend did not return to the pool: " + afterRecovery);
    }

    // ------------------------------------------------------------------
    // Test 6: all backends down
    // ------------------------------------------------------------------

    @Test
    void staysAliveAndFailsGracefullyWhenAllBackendsAreDown() throws Exception {
        TestTcpBackend a = addBackend("backend-a", "Backend-A");
        TestTcpBackend b = addBackend("backend-b", "Backend-B");
        startProxy();

        a.stop();
        b.stop();
        TestSupport.await("both backends to become UNHEALTHY", Duration.ofSeconds(6),
                () -> registry.get("backend-a").getState() == BackendState.UNHEALTHY
                        && registry.get("backend-b").getState() == BackendState.UNHEALTHY);

        String response = TestSupport.request(proxy.getBoundPort(), "PING");
        assertTrue(response != null && response.startsWith("NETROUTE: no healthy backend"),
                () -> "Expected graceful failure message, got: " + response);
        assertTrue(proxy.isRunning());
        TestSupport.await("failed connection metric", Duration.ofSeconds(3),
                () -> metrics.getFailedConnections() >= 1);

        // Recovery after total outage.
        a.start();
        TestSupport.await("backend-a recovery", Duration.ofSeconds(6),
                () -> registry.get("backend-a").getState() == BackendState.HEALTHY);
        assertEquals("PONG Backend-A", TestSupport.request(proxy.getBoundPort(), "PING"));
    }

    // ------------------------------------------------------------------
    // Test 7: concurrent clients
    // ------------------------------------------------------------------

    @Test
    void handlesConcurrentClientsWithoutCounterLeaks() throws Exception {
        addBackend("backend-a", "Backend-A");
        addBackend("backend-b", "Backend-B");
        addBackend("backend-c", "Backend-C");
        startProxy();

        int clientCount = 40;
        int messages = 3;
        ExecutorService clients = Executors.newFixedThreadPool(clientCount);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(clientCount);
        AtomicInteger failures = new AtomicInteger();
        List<String> errors = Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < clientCount; i++) {
            clients.execute(() -> {
                try {
                    startGate.await();
                    try (TestSupport.HeldConnection connection =
                                 TestSupport.HeldConnection.open(proxy.getBoundPort())) {
                        String info = connection.send("INFO");
                        if (info == null || !info.contains("name=")) {
                            throw new IOException("invalid INFO response: " + info);
                        }
                        for (int message = 1; message < messages; message++) {
                            String pong = connection.send("PING");
                            if (pong == null || !pong.startsWith("PONG ")) {
                                throw new IOException("invalid PING response: " + pong);
                            }
                        }
                    }
                } catch (Exception e) {
                    failures.incrementAndGet();
                    if (errors.size() < 5) {
                        errors.add(e.getClass().getSimpleName() + ": " + e.getMessage());
                    }
                } finally {
                    done.countDown();
                }
            });
        }

        startGate.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "Concurrent clients did not finish");
        clients.shutdownNow();
        assertTrue(clients.awaitTermination(5, TimeUnit.SECONDS));

        assertEquals(0, failures.get(), () -> "Client failures: " + errors);
        TestSupport.await("all active connections to close", Duration.ofSeconds(10),
                () -> metrics.getActiveConnections() == 0);

        assertEquals(clientCount, metrics.getTotalConnections());
        assertEquals(clientCount, metrics.getSuccessfulConnections());
        assertEquals(0, metrics.getFailedConnections());
        assertEquals(clientCount * messages, metrics.getClientMessages());
        assertEquals(clientCount * messages, metrics.getBackendMessages());

        long backendActive = 0;
        long backendTotal = 0;
        for (BackendServer backend : registry.getAll()) {
            assertTrue(backend.getActiveConnections() >= 0);
            backendActive += backend.getActiveConnections();
            backendTotal += backend.getTotalConnections();
        }
        assertEquals(0, backendActive);
        assertEquals(clientCount, backendTotal);
    }

    // ------------------------------------------------------------------
    // Test 8: connect-time retry is counted separately from backend failure
    // ------------------------------------------------------------------

    @Test
    void connectTimeRetryIsCountedSeparatelyFromBackendFailure() throws Exception {
        addBackend("backend-a", "Backend-A");
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        registry.add(new BackendServer("backend-b", "Backend-B", "127.0.0.1", deadPort, 1,
                true, BackendState.HEALTHY, 50));

        // No health monitor here: Backend-B stays eligible so the proxy must use
        // its connect-time retry path instead of health-based exclusion.
        algorithmManager = new AlgorithmManager(properties, eventLog);
        proxy = new TcpProxyServer(properties, registry, algorithmManager, metrics, tracker, eventLog);
        proxy.start();

        for (int i = 0; i < 6; i++) {
            assertEquals("Backend-A", nameOf(requestInfo()));
        }

        assertTrue(metrics.getFailoverCount() >= 1,
                "A retry after a refused connect must increment the connection-failover counter");
        assertEquals(0, metrics.getBackendFailureCount(),
                "A connect-time retry is not a health-based backend failure");
        assertEquals(0, metrics.getFailedConnections(),
                "The client connection must still succeed after the retry");
    }

    // ------------------------------------------------------------------
    // Test 9: concurrent connection cap is a hard limit
    // ------------------------------------------------------------------

    @Test
    void enforcesConcurrentConnectionCapWithoutOvershoot() throws Exception {
        addBackend("backend-a", "Backend-A");
        int cap = 3;
        properties.getProxy().setMaxConcurrentConnections(cap);
        startProxy();

        List<Socket> accepted = new ArrayList<>();
        int rejected = 0;
        try {
            for (int i = 0; i < 10; i++) {
                Socket socket = new Socket("127.0.0.1", proxy.getBoundPort());
                socket.setSoTimeout(1500);
                String line = null;
                try {
                    line = new BufferedReader(new InputStreamReader(
                            socket.getInputStream(), StandardCharsets.UTF_8)).readLine();
                } catch (SocketTimeoutException expected) {
                    // No rejection message means the slot was reserved and the
                    // connection is being proxied.
                }
                if (line != null && line.contains("Connection limit reached")) {
                    rejected++;
                    socket.close();
                } else {
                    accepted.add(socket);
                }
            }

            assertEquals(cap, accepted.size(),
                    "At most the configured cap may be admitted");
            assertEquals(10 - cap, rejected, "Every connection above the cap must be rejected");
            assertEquals(cap, metrics.getActiveConnections(),
                    "Active connections must never exceed the cap");
        } finally {
            for (Socket socket : accepted) {
                socket.close();
            }
        }

        TestSupport.await("all capped connections to close", Duration.ofSeconds(5),
                () -> metrics.getActiveConnections() == 0);
        assertEquals(10, metrics.getTotalConnections());
        assertEquals(cap, metrics.getSuccessfulConnections());
        assertEquals(10 - cap, metrics.getFailedConnections());
        assertEquals(10 - cap, metrics.getRejectedConnections());
        assertEquals(metrics.getTotalConnections(),
                metrics.getSuccessfulConnections() + metrics.getFailedConnections(),
                "totalConnections must equal successful + failed");
    }

    // ------------------------------------------------------------------
    // Test 10: graceful shutdown
    // ------------------------------------------------------------------

    @Test
    void gracefulShutdownReleasesPortAndStopsThreads() throws Exception {
        addBackend("backend-a", "Backend-A");
        Set<Long> preExistingThreads = Thread.getAllStackTraces().keySet().stream()
                .map(Thread::threadId)
                .collect(java.util.stream.Collectors.toSet());
        startProxy();
        int port = proxy.getBoundPort();
        assertTrue(requestInfo().contains("name=Backend-A"));

        proxy.stop();
        health.stop();
        assertFalse(proxy.isRunning());

        // The listening port must be reusable immediately after shutdown.
        try (ServerSocket rebound = new ServerSocket()) {
            rebound.setReuseAddress(true);
            rebound.bind(new InetSocketAddress("127.0.0.1", port));
            assertTrue(rebound.isBound());
        }

        TestSupport.await("active connections to drain", Duration.ofSeconds(3),
                () -> metrics.getActiveConnections() == 0);

        TestSupport.await("proxy threads to terminate", Duration.ofSeconds(5), () -> {
            Set<Thread> threads = Thread.getAllStackTraces().keySet();
            return threads.stream().noneMatch(thread -> {
                String name = thread.getName();
                return thread.isAlive()
                        && !preExistingThreads.contains(thread.threadId())
                        && (name.startsWith("netroute-relay-")
                        || name.startsWith("netroute-client-")
                        || name.startsWith("netroute-accept")
                        || name.startsWith("netroute-health-"));
            });
        });
    }
}
