package com.netroute.proxy;

import com.netroute.events.EventLog;
import com.netroute.events.EventType;
import com.netroute.metrics.ConnectionTracker;
import com.netroute.metrics.MetricsCollector;
import com.netroute.model.BackendServer;
import com.netroute.model.ConnectionRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One proxied client connection.
 *
 * <p>Two independent relay tasks copy bytes in both directions. When a direction
 * reaches end-of-stream, only the output side of the destination is half-closed so
 * request/response protocols that use half-close still work. A connection is
 * finalized exactly once after both directions finish (or after an error closes
 * both sockets).</p>
 */
public class ProxyConnection {

    private static final Logger log = LoggerFactory.getLogger(ProxyConnection.class);

    private final Socket clientSocket;
    private final Socket backendSocket;
    private final BackendServer backend;
    private final ConnectionRecord record;
    private final MetricsCollector metrics;
    private final ConnectionTracker tracker;
    private final EventLog eventLog;
    private final Set<ProxyConnection> activeConnections;
    private final MessageObserver observer;
    private final int bufferSize;
    private final AtomicBoolean expectedClose;

    private final AtomicInteger remainingDirections = new AtomicInteger(2);
    private final AtomicBoolean finalized = new AtomicBoolean(false);
    private final AtomicReference<String> firstError = new AtomicReference<>();

    public ProxyConnection(Socket clientSocket,
                           Socket backendSocket,
                           BackendServer backend,
                           ConnectionRecord record,
                           MetricsCollector metrics,
                           ConnectionTracker tracker,
                           EventLog eventLog,
                           Set<ProxyConnection> activeConnections,
                           int bufferSize,
                           boolean messageTracking,
                           AtomicBoolean expectedClose) {
        this.clientSocket = clientSocket;
        this.backendSocket = backendSocket;
        this.backend = backend;
        this.record = record;
        this.metrics = metrics;
        this.tracker = tracker;
        this.eventLog = eventLog;
        this.activeConnections = activeConnections;
        this.bufferSize = bufferSize;
        this.expectedClose = expectedClose;
        this.observer = new MessageObserver(messageTracking, backend, metrics, record);
    }

    public long getConnectionId() {
        return record.getId();
    }

    /** Submits both relay directions. Never throws; a rejected task closes the connection. */
    public void start(ExecutorService relayExecutor) {
        if (relayExecutor.isShutdown()) {
            firstError.compareAndSet(null, "Relay executor is shut down");
            closeSockets();
            finalizeConnection();
            return;
        }
        try {
            relayExecutor.execute(() -> relay(clientSocket, backendSocket, true));
            relayExecutor.execute(() -> relay(backendSocket, clientSocket, false));
        } catch (RuntimeException e) {
            firstError.compareAndSet(null, "Unable to schedule relay task");
            closeSockets();
            finalizeConnection();
        }
    }

    /** Closes both sockets; used by graceful shutdown. */
    public void close() {
        expectedClose.set(true);
        closeSockets();
    }

    private void relay(Socket source, Socket destination, boolean clientToBackend) {
        byte[] buffer = new byte[bufferSize];
        try {
            InputStream in = source.getInputStream();
            OutputStream out = destination.getOutputStream();
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (clientToBackend) {
                    observer.observeClientBytes(buffer, read);
                    record.addBytesToBackend(read);
                    metrics.recordBytesToBackend(read);
                    backend.recordBytesToBackend(read);
                } else {
                    observer.observeBackendBytes(buffer, read);
                    record.addBytesToClient(read);
                    metrics.recordBytesToClient(read);
                    backend.recordBytesToClient(read);
                }
                out.write(buffer, 0, read);
                // Flush each chunk so interactive request/response protocols stay responsive.
                out.flush();
            }
            // Propagate end-of-stream without closing the reverse direction.
            try {
                destination.shutdownOutput();
            } catch (IOException ignored) {
                // Destination may already be closed.
            }
        } catch (SocketTimeoutException e) {
            markError("Connection idle timeout");
        } catch (SocketException e) {
            if (!expectedClose.get()) {
                markError(clientToBackend ? "Client connection closed unexpectedly"
                        : "Backend connection closed unexpectedly");
            }
        } catch (IOException e) {
            if (!expectedClose.get()) {
                markError(clientToBackend ? "Client read/write error" : "Backend read/write error");
                log.debug("Relay I/O error on connection {}: {}", record.getId(), e.toString());
            }
        } finally {
            onDirectionFinished();
        }
    }

    private void markError(String detail) {
        firstError.compareAndSet(null, detail);
        // Closing both sockets unblocks the opposite relay thread.
        closeSockets();
    }

    private void onDirectionFinished() {
        if (remainingDirections.decrementAndGet() == 0) {
            finalizeConnection();
        }
    }

    private void finalizeConnection() {
        if (!finalized.compareAndSet(false, true)) {
            return;
        }
        closeSockets();
        backend.recordConnectionClosed();
        long durationMs = record.durationMs(System.currentTimeMillis());
        metrics.recordCompleted(durationMs);

        String error = firstError.get();
        ConnectionRecord.Status status;
        String detail;
        if (error != null && !expectedClose.get()) {
            status = ConnectionRecord.Status.FAILED;
            detail = error;
            metrics.recordError();
        } else {
            status = ConnectionRecord.Status.COMPLETED;
            detail = expectedClose.get() ? "Closed during shutdown" : "Connection closed";
        }
        tracker.complete(record, status, detail);
        activeConnections.remove(this);

        String summary = "Connection " + record.getId() + " to " + backend.getName()
                + " closed after " + durationMs + "ms (client->backend "
                + record.getBytesToBackend() + " bytes, backend->client "
                + record.getBytesToClient() + " bytes)";
        if (status == ConnectionRecord.Status.FAILED) {
            eventLog.warn(EventType.CONNECTION_ERROR, backend.getId(), record.getId(), summary + ": " + detail);
        } else {
            eventLog.info(EventType.CLIENT_DISCONNECTED, backend.getId(), record.getId(), summary);
        }
    }

    private void closeSockets() {
        closeQuietly(clientSocket);
        closeQuietly(backendSocket);
    }

    private void closeQuietly(Socket socket) {
        try {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        } catch (IOException ignored) {
            // Nothing useful to do while closing.
        }
    }
}
