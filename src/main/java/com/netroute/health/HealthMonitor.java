package com.netroute.health;

import com.netroute.backend.BackendRegistry;
import com.netroute.config.NetRouteProperties;
import com.netroute.events.EventLog;
import com.netroute.events.EventType;
import com.netroute.metrics.MetricsCollector;
import com.netroute.model.BackendServer;
import com.netroute.model.BackendState;
import com.netroute.model.HealthTransition;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Periodically opens a real TCP connection to every enabled backend.
 *
 * <p>A successful three-way handshake counts as a healthy check. Consecutive
 * failures beyond the configured threshold mark the backend UNHEALTHY and remove
 * it from routing; consecutive successes move it through RECOVERING back to
 * HEALTHY. Checks for all backends run in parallel on a bounded pool, and a fixed
 * delay between ticks prevents overlapping runs.</p>
 */
@Component
public class HealthMonitor implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(HealthMonitor.class);

    private final NetRouteProperties properties;
    private final BackendRegistry registry;
    private final EventLog eventLog;
    private final MetricsCollector metrics;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Set<String> inFlightChecks = ConcurrentHashMap.newKeySet();
    private volatile ScheduledExecutorService scheduler;
    private volatile ExecutorService workers;

    public HealthMonitor(NetRouteProperties properties, BackendRegistry registry, EventLog eventLog,
                         MetricsCollector metrics) {
        this.properties = properties;
        this.registry = registry;
        this.eventLog = eventLog;
        this.metrics = metrics;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        int workerCount = Math.max(1, properties.getHealth().getThreads());
        scheduler = Executors.newSingleThreadScheduledExecutor(namedFactory("netroute-health-scheduler"));
        workers = Executors.newFixedThreadPool(workerCount, namedFactory("netroute-health-worker"));
        long interval = properties.getHealth().getIntervalMs();
        scheduler.scheduleWithFixedDelay(this::runChecksSafely, 0, interval, TimeUnit.MILLISECONDS);
        log.info("Health monitor started: interval={}ms timeout={}ms failureThreshold={} recoveryThreshold={}",
                interval, properties.getHealth().getTimeoutMs(),
                properties.getHealth().getFailureThreshold(),
                properties.getHealth().getRecoveryThreshold());
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ScheduledExecutorService localScheduler = scheduler;
        ExecutorService localWorkers = workers;
        if (localScheduler != null) {
            localScheduler.shutdownNow();
        }
        if (localWorkers != null) {
            localWorkers.shutdownNow();
        }
        awaitTermination(localScheduler);
        awaitTermination(localWorkers);
        log.info("Health monitor stopped");
    }

    @PreDestroy
    void preDestroy() {
        stop();
    }

    private void awaitTermination(ExecutorService executor) {
        if (executor == null) {
            return;
        }
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                log.warn("Health-check executor did not terminate within 2 seconds");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    /** Start after the proxy so checks begin once the listener is ready; stop before it. */
    @Override
    public int getPhase() {
        return 20;
    }

    /** Runs an extra check immediately (used after a backend is added or enabled). */
    public void checkNow(BackendServer backend) {
        if (!running.get() || workers == null || backend.getState() == BackendState.DISABLED) {
            return;
        }
        try {
            workers.execute(() -> checkSafely(backend));
        } catch (RuntimeException e) {
            log.debug("Unable to schedule immediate health check: {}", e.toString());
        }
    }

    private void runChecksSafely() {
        if (!running.get()) {
            return;
        }
        try {
            List<BackendServer> targets = new ArrayList<>();
            for (BackendServer backend : registry.getAll()) {
                if (backend.getState() != BackendState.DISABLED) {
                    targets.add(backend);
                }
            }
            if (targets.isEmpty()) {
                return;
            }
            List<CompletableFuture<Void>> tasks = new ArrayList<>(targets.size());
            for (BackendServer backend : targets) {
                tasks.add(CompletableFuture.runAsync(() -> checkSafely(backend), workers));
            }
            // Never wait forever: shutdownNow() can drain queued tasks, leaving their
            // futures incomplete. A bounded wait also protects the scheduler thread.
            long waitMs = Math.max(1000, properties.getHealth().getIntervalMs()
                    + properties.getHealth().getTimeoutMs());
            CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new))
                    .get(waitMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            log.debug("Health-check tick exceeded {}ms; continuing", properties.getHealth().getIntervalMs());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            log.debug("Health-check task failed: {}", e.getCause() == null ? e.toString() : e.getCause().toString());
        } catch (RuntimeException e) {
            // A scheduler task must never die because of one unexpected error.
            log.warn("Health-check tick failed: {}", e.toString());
        }
    }

    private void checkSafely(BackendServer backend) {
        if (!running.get() || backend.getState() == BackendState.DISABLED) {
            return;
        }
        // A scheduled tick and an immediate checkNow() can otherwise overlap for the
        // same backend, advancing the failure/recovery streak twice per interval.
        if (!inFlightChecks.add(backend.getId())) {
            log.debug("Skipping overlapping health check for {}", backend.getId());
            return;
        }
        long startedNanos = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(backend.getHost(), backend.getPort()),
                    properties.getHealth().getTimeoutMs());
            // Keep at least 1 ms: sub-millisecond loopback connects must still count as
            // a real positive latency sample instead of collapsing to "unmeasured".
            long latencyMs = Math.max(1, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            applySuccess(backend, latencyMs);
        } catch (IOException | RuntimeException e) {
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
            applyFailure(backend, latencyMs, safeReason(e));
        } finally {
            inFlightChecks.remove(backend.getId());
        }
    }

    private void applySuccess(BackendServer backend, long latencyMs) {
        HealthTransition transition = backend.onHealthCheckSuccess(
                System.currentTimeMillis(), latencyMs, properties.getHealth().getRecoveryThreshold());
        if (transition == null) {
            log.debug("Health check OK: backend={} latency={}ms", backend.getId(), latencyMs);
            return;
        }
        if (transition.current() == BackendState.RECOVERING) {
            eventLog.info(EventType.BACKEND_RECOVERING, backend.getId(), null,
                    "Backend " + backend.getName() + " is responding again ("
                            + backend.getConsecutiveHealthSuccesses() + "/"
                            + properties.getHealth().getRecoveryThreshold() + " successful checks)");
        } else if (transition.current() == BackendState.HEALTHY) {
            eventLog.info(EventType.BACKEND_RECOVERED, backend.getId(), null,
                    "Backend " + backend.getName() + " recovered and returned to the routing pool");
        }
    }

    private void applyFailure(BackendServer backend, long latencyMs, String reason) {
        int previousConsecutiveFailures = backend.getConsecutiveHealthFailures();
        HealthTransition transition = backend.onHealthCheckFailure(
                System.currentTimeMillis(), latencyMs, reason,
                properties.getHealth().getFailureThreshold());
        if (transition != null) {
            metrics.recordBackendFailure();
            eventLog.warn(EventType.BACKEND_FAILED, backend.getId(), null,
                    "Backend " + backend.getName() + " marked UNHEALTHY: " + transition.reason());
        } else if (previousConsecutiveFailures == 0) {
            // Log the first failure of a new streak; the dashboard history records every attempt.
            eventLog.warn(EventType.HEALTH_CHECK_FAILED, backend.getId(), null,
                    "Health check failed for " + backend.getName() + ": " + reason
                            + " (failure " + backend.getConsecutiveHealthFailures() + "/"
                            + properties.getHealth().getFailureThreshold() + ")");
        } else {
            log.debug("Health check still failing: backend={} failures={} reason={}",
                    backend.getId(), backend.getConsecutiveHealthFailures(), reason);
        }
    }

    private String safeReason(Throwable e) {
        String message = e.getMessage();
        String reason = (message == null || message.isBlank()) ? e.getClass().getSimpleName()
                : e.getClass().getSimpleName() + ": " + message;
        return reason.length() > 200 ? reason.substring(0, 200) : reason;
    }

    private ThreadFactory namedFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
