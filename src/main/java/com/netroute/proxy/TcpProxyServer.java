package com.netroute.proxy;

import com.netroute.backend.BackendRegistry;
import com.netroute.balancing.AlgorithmManager;
import com.netroute.config.NetRouteProperties;
import com.netroute.events.EventLog;
import com.netroute.events.EventType;
import com.netroute.metrics.ConnectionTracker;
import com.netroute.metrics.MetricsCollector;
import com.netroute.model.BackendServer;
import com.netroute.model.ConnectionRecord;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The NetRoute TCP load balancer.
 *
 * <p>This is a real transport-layer proxy: it accepts TCP connections, selects a
 * healthy backend, opens a second TCP connection and forwards bytes in both
 * directions. It makes no HTTP assumptions and never parses or rewrites traffic.
 * The only protocol-aware component is the optional metrics observer, which merely
 * counts newline bytes to report message counts and round-trip latency.</p>
 */
@Component
public class TcpProxyServer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(TcpProxyServer.class);

    private final NetRouteProperties properties;
    private final BackendRegistry registry;
    private final AlgorithmManager algorithmManager;
    private final MetricsCollector metrics;
    private final ConnectionTracker tracker;
    private final EventLog eventLog;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicBoolean expectedClose = new AtomicBoolean(false);
    private final Set<ProxyConnection> activeConnections = ConcurrentHashMap.newKeySet();
    private final Set<Socket> pendingClientSockets = ConcurrentHashMap.newKeySet();

    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile ThreadPoolExecutor clientExecutor;
    private volatile ThreadPoolExecutor relayExecutor;
    private volatile int boundPort = -1;

    public TcpProxyServer(NetRouteProperties properties,
                          BackendRegistry registry,
                          AlgorithmManager algorithmManager,
                          MetricsCollector metrics,
                          ConnectionTracker tracker,
                          EventLog eventLog) {
        this.properties = properties;
        this.registry = registry;
        this.algorithmManager = algorithmManager;
        this.metrics = metrics;
        this.tracker = tracker;
        this.eventLog = eventLog;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        shuttingDown.set(false);
        expectedClose.set(false);

        NetRouteProperties.Proxy proxy = properties.getProxy();
        clientExecutor = newPool("netroute-client", proxy.getClientThreads(),
                proxy.getClientQueueCapacity(), new ThreadPoolExecutor.AbortPolicy());
        relayExecutor = newPool("netroute-relay", proxy.getRelayThreads(),
                proxy.getRelayQueueCapacity(), new ThreadPoolExecutor.AbortPolicy());

        ServerSocket socket = null;
        try {
            socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(proxy.getPort()), 200);
        } catch (IOException e) {
            closeQuietly(socket);
            running.set(false);
            shutdownExecutor(clientExecutor);
            shutdownExecutor(relayExecutor);
            throw new IllegalStateException("Unable to bind NetRoute TCP listener on port "
                    + proxy.getPort() + ": " + e.getMessage(), e);
        }
        serverSocket = socket;
        boundPort = socket.getLocalPort();

        acceptThread = new Thread(this::acceptLoop, "netroute-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();

        String message = "NetRoute TCP proxy listening on port " + boundPort
                + " with algorithm " + algorithmManager.getCurrentAlgorithm().getDisplayName()
                + " and " + registry.size() + " configured backend(s)";
        eventLog.info(EventType.SYSTEM_STARTED, null, null, message);
        log.info(message);
    }

    private ThreadPoolExecutor newPool(String prefix, int threads, int queueCapacity,
                                       java.util.concurrent.RejectedExecutionHandler handler) {
        AtomicInteger counter = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, prefix + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueCapacity), factory, handler);
    }

    private void acceptLoop() {
        ServerSocket listener = serverSocket;
        while (running.get() && listener != null && !listener.isClosed()) {
            Socket client;
            try {
                client = listener.accept();
            } catch (SocketException e) {
                if (running.get()) {
                    log.warn("TCP listener stopped unexpectedly: {}", e.getMessage());
                }
                break;
            } catch (IOException e) {
                if (running.get()) {
                    log.warn("Temporary accept error: {}", e.toString());
                    sleepBriefly();
                    continue;
                }
                break;
            }

            try {
                configureClientSocket(client);
            } catch (IOException e) {
                closeQuietly(client);
                continue;
            }
            pendingClientSockets.add(client);

            if (shuttingDown.get()) {
                metrics.recordRejectedConnection();
                rejectClient(client, "NetRoute is shutting down");
                continue;
            }
            if (!metrics.tryReserveConnection(properties.getProxy().getMaxConcurrentConnections())) {
                metrics.recordRejectedConnection();
                rejectClient(client, "Connection limit reached");
                continue;
            }
            try {
                clientExecutor.execute(() -> handleClient(client));
            } catch (RejectedExecutionException e) {
                // The slot was reserved but no worker will run, so release it and
                // count this connection as rejected (totalConnections is already counted).
                metrics.releaseReservedConnection();
                metrics.recordRejected();
                rejectClient(client, "Client thread pool saturated");
            }
        }
        log.debug("Accept loop ended");
    }

    private void handleClient(Socket client) {
        String clientAddress = clientAddress(client);
        // The connection slot was already reserved atomically in the accept loop.
        ConnectionRecord record = tracker.create(clientAddress);
        eventLog.info(EventType.CLIENT_ACCEPTED, null, record.getId(),
                "Client connected from " + clientAddress);

        if (shuttingDown.get()) {
            metrics.recordRejected();
            finishEarly(client, record, "NetRoute is shutting down", ConnectionRecord.Status.REJECTED);
            return;
        }

        ConnectResult result = null;
        boolean established = false;
        try {
            result = connectWithFailover(record);
            if (result == null) {
                metrics.recordConnectionFailure();
                sendText(client, "NETROUTE: no healthy backend available\n");
                drainAndClose(client);
                finishEarly(client, record, "No healthy backend available", ConnectionRecord.Status.REJECTED);
                eventLog.warn(EventType.CLIENT_REJECTED, null, record.getId(),
                        "Connection " + record.getId() + " rejected: no healthy backend available");
                return;
            }

            BackendServer backend = result.backend();
            established = true;
            if (shuttingDown.get()) {
                // Close both sockets: the client was removed from pendingClientSockets,
                // so stop() can no longer reach it.
                closeQuietly(client);
                closeQuietly(result.socket());
                pendingClientSockets.remove(client);
                metrics.recordConnectionFailure();
                tracker.complete(record, ConnectionRecord.Status.COMPLETED, "Closed during shutdown");
                metrics.recordCompleted(record.durationMs(System.currentTimeMillis()));
                return;
            }
            record.setBackend(backend);
            record.markActive();
            backend.recordConnectionOpened();
            metrics.recordBackendEstablished();
            eventLog.info(EventType.BACKEND_CONNECTED, backend.getId(), record.getId(),
                    "Connection " + record.getId() + " established to " + backend.getName()
                            + " (" + backend.getAddress() + ")");

            ProxyConnection connection = new ProxyConnection(
                    client,
                    result.socket(),
                    backend,
                    record,
                    metrics,
                    tracker,
                    eventLog,
                    activeConnections,
                    properties.getProxy().getBufferSize(),
                    properties.getProxy().isMessageTrackingEnabled(),
                    expectedClose);
            activeConnections.add(connection);
            pendingClientSockets.remove(client);
            connection.start(relayExecutor);
        } catch (RuntimeException e) {
            closeQuietly(client);
            pendingClientSockets.remove(client);
            if (result != null) {
                closeQuietly(result.socket());
                if (established) {
                    result.backend().recordConnectionClosed();
                }
            }
            if (!established) {
                metrics.recordConnectionFailure();
            } else {
                metrics.recordError();
            }
            long duration = record.durationMs(System.currentTimeMillis());
            tracker.complete(record, ConnectionRecord.Status.FAILED, "Connection setup failed");
            metrics.recordCompleted(duration);
            eventLog.error(EventType.CONNECTION_ERROR, null, record.getId(),
                    "Connection " + record.getId() + " failed during setup: " + safeReason(e));
        }
    }

    /**
     * Selects a backend and opens a TCP connection. If the first choice refuses the
     * connection, the failed backend is excluded and another healthy backend is
     * tried (up to three distinct backends). This is the fast failover path that
     * complements periodic health checks.
     */
    private ConnectResult connectWithFailover(ConnectionRecord record) {
        Set<String> excluded = new HashSet<>();
        int maxAttempts = 3;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            List<BackendServer> eligible = new ArrayList<>();
            for (BackendServer backend : registry.getEligible()) {
                if (!excluded.contains(backend.getId())) {
                    eligible.add(backend);
                }
            }
            if (eligible.isEmpty()) {
                return null;
            }
            BackendServer backend = algorithmManager.select(eligible);
            if (backend == null) {
                return null;
            }
            eventLog.info(EventType.BACKEND_SELECTED, backend.getId(), record.getId(),
                    "Selected " + backend.getName() + " for connection " + record.getId()
                            + " using " + algorithmManager.getCurrentAlgorithm().getDisplayName());

            Socket socket = new Socket();
            try {
                socket.setTcpNoDelay(true);
                socket.setKeepAlive(true);
                int idleTimeout = properties.getProxy().getClientIdleTimeoutMs();
                if (idleTimeout > 0) {
                    socket.setSoTimeout(idleTimeout);
                }
                socket.connect(new InetSocketAddress(backend.getHost(), backend.getPort()),
                        properties.getProxy().getConnectTimeoutMs());
                if (attempt > 1) {
                    metrics.recordFailover();
                }
                return new ConnectResult(backend, socket);
            } catch (IOException | RuntimeException e) {
                closeQuietly(socket);
                excluded.add(backend.getId());
                backend.recordConnectionFailure();
                metrics.recordError();
                eventLog.warn(EventType.BACKEND_CONNECTION_FAILED, backend.getId(), record.getId(),
                        "Could not connect to " + backend.getName() + " (" + backend.getAddress()
                                + "): " + safeReason(e));
                if (attempt < maxAttempts) {
                    eventLog.info(EventType.BACKEND_CONNECT_RETRY, backend.getId(), record.getId(),
                            "Retrying connection " + record.getId() + " with another healthy backend");
                }
            }
        }
        return null;
    }

    /**
     * Sends a rejection message and closes the socket. Callers are responsible for
     * updating the counters: either {@code recordRejectedConnection()} when no slot
     * was reserved, or {@code releaseReservedConnection() + recordRejected()} when
     * a reserved slot could not be dispatched.
     */
    private void rejectClient(Socket client, String reason) {
        pendingClientSockets.remove(client);
        sendText(client, "NETROUTE: " + reason + "\n");
        drainAndClose(client);
        eventLog.warn(EventType.CLIENT_REJECTED, null, null,
                "Client " + clientAddress(client) + " rejected: " + reason);
    }

    private void finishEarly(Socket client, ConnectionRecord record, String detail,
                             ConnectionRecord.Status status) {
        pendingClientSockets.remove(client);
        closeQuietly(client);
        tracker.complete(record, status, detail);
        metrics.recordCompleted(record.durationMs(System.currentTimeMillis()));
    }

    private void configureClientSocket(Socket client) throws IOException {
        client.setTcpNoDelay(true);
        client.setKeepAlive(true);
        int idleTimeout = properties.getProxy().getClientIdleTimeoutMs();
        if (idleTimeout > 0) {
            client.setSoTimeout(idleTimeout);
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        shuttingDown.set(true);
        eventLog.info(EventType.SYSTEM_STOPPING, null, null,
                "NetRoute stopping: no longer accepting new client connections");

        closeQuietly(serverSocket);
        Thread thread = acceptThread;
        if (thread != null) {
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        // Give established connections a chance to finish on their own.
        long deadline = System.currentTimeMillis() + properties.getProxy().getShutdownGraceMs();
        while (!activeConnections.isEmpty() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        expectedClose.set(true);
        for (ProxyConnection connection : new ArrayList<>(activeConnections)) {
            connection.close();
        }
        for (Socket socket : new ArrayList<>(pendingClientSockets)) {
            closeQuietly(socket);
        }

        shutdownExecutor(clientExecutor);
        shutdownExecutor(relayExecutor);
        activeConnections.clear();
        pendingClientSockets.clear();

        eventLog.info(EventType.SYSTEM_STOPPED, null, null,
                "NetRoute TCP proxy stopped; listening port released");
        log.info("TCP proxy stopped; port {} released", boundPort);
    }

    @PreDestroy
    void preDestroy() {
        stop();
    }

    private void shutdownExecutor(ThreadPoolExecutor executor) {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                    log.warn("Executor did not terminate cleanly");
                }
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        ServerSocket listener = serverSocket;
        return running.get() && listener != null && !listener.isClosed();
    }

    /** Start the proxy before the health monitor (phase 20). */
    @Override
    public int getPhase() {
        return 10;
    }

    public int getBoundPort() {
        return boundPort;
    }

    public int getActiveConnectionCount() {
        return activeConnections.size();
    }

    private String clientAddress(Socket client) {
        if (client.getRemoteSocketAddress() instanceof InetSocketAddress address) {
            return address.getAddress().getHostAddress() + ":" + address.getPort();
        }
        return String.valueOf(client.getRemoteSocketAddress());
    }

    private void sendText(Socket socket, String text) {
        try {
            OutputStream out = socket.getOutputStream();
            out.write(text.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException ignored) {
            // The client may have disconnected already.
        }
    }

    /**
     * Half-closes the output and briefly drains the client's input before closing.
     * Closing a socket that still has unread inbound data can make the OS send RST,
     * which may discard the rejection line before the client reads it. Draining makes
     * the friendly error message reliable without keeping the socket open indefinitely.
     */
    private void drainAndClose(Socket socket) {
        try {
            socket.shutdownOutput();
            socket.setSoTimeout(250);
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[256];
            long deadline = System.currentTimeMillis() + 250;
            while (System.currentTimeMillis() < deadline) {
                if (in.read(buffer) == -1) {
                    break;
                }
            }
        } catch (IOException ignored) {
            // Timeout or reset: the message was already flushed.
        } finally {
            closeQuietly(socket);
        }
    }

    private String safeReason(Throwable e) {
        String message = e.getMessage();
        String reason = (message == null || message.isBlank()) ? e.getClass().getSimpleName()
                : e.getClass().getSimpleName() + ": " + message;
        return reason.length() > 200 ? reason.substring(0, 200) : reason;
    }

    private void sleepBriefly() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void closeQuietly(ServerSocket socket) {
        try {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        } catch (IOException ignored) {
            // Nothing useful to do.
        }
    }

    private void closeQuietly(Socket socket) {
        try {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        } catch (IOException ignored) {
            // Nothing useful to do.
        }
    }

    private record ConnectResult(BackendServer backend, Socket socket) {
    }
}
