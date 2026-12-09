package com.netroute.backend;

import com.netroute.config.NetRouteProperties;
import com.netroute.events.EventLog;
import com.netroute.events.EventType;
import com.netroute.model.BackendServer;
import com.netroute.model.BackendState;
import com.netroute.model.HealthTransition;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Thread-safe registry of all backends known to NetRoute.
 *
 * <p>Backends declared in configuration are validated at startup. The REST API can
 * add or remove backends at runtime. The registry never exposes its internal map,
 * so callers cannot mutate state without going through the synchronized methods.</p>
 */
@Component
public class BackendRegistry {

    private static final Pattern ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,40}");
    private static final Pattern HOST_PATTERN = Pattern.compile("[A-Za-z0-9._:\\-\\[\\]]{1,255}");

    private final Map<String, BackendServer> backends = new ConcurrentHashMap<>();
    private final NetRouteProperties properties;
    private final EventLog eventLog;

    public BackendRegistry(NetRouteProperties properties, EventLog eventLog) {
        this.properties = properties;
        this.eventLog = eventLog;
    }

    @PostConstruct
    void loadConfiguredBackends() {
        if (properties.getBackends().isEmpty()) {
            eventLog.warn(EventType.CONFIGURATION_WARNING, null, null,
                    "No backends configured. NetRoute will start, but new client connections will be rejected.");
            return;
        }
        for (NetRouteProperties.BackendDefinition definition : properties.getBackends()) {
            BackendServer backend = new BackendServer(
                    definition.getId().trim(),
                    definition.getName().trim(),
                    definition.getHost().trim(),
                    definition.getPort(),
                    definition.getWeight(),
                    definition.isEnabled(),
                    BackendState.HEALTHY,
                    properties.getHealth().getHistorySize());
            addInternal(backend, true);
        }
    }

    /** Adds a backend configured at startup. */
    public synchronized BackendServer add(BackendServer backend) {
        addInternal(backend, false);
        return backend;
    }

    private void addInternal(BackendServer backend, boolean startup) {
        validate(backend);
        if (backends.containsKey(backend.getId())) {
            throw new InvalidBackendException("A backend with id '" + backend.getId() + "' already exists");
        }
        backends.put(backend.getId(), backend);
        if (!startup) {
            eventLog.info(EventType.BACKEND_ADDED, backend.getId(), null,
                    "Backend " + backend.getName() + " registered at " + backend.getAddress());
        }
    }

    /** Validates a backend definition before it is added. */
    public static void validate(BackendServer backend) {
        if (backend.getId() == null || !ID_PATTERN.matcher(backend.getId()).matches()) {
            throw new InvalidBackendException(
                    "Backend id must be 1-40 characters using letters, digits, '_' or '-'");
        }
        if (backend.getName() == null || backend.getName().isBlank() || backend.getName().length() > 80) {
            throw new InvalidBackendException("Backend name is required (max 80 characters)");
        }
        if (backend.getHost() == null || !HOST_PATTERN.matcher(backend.getHost()).matches()) {
            throw new InvalidBackendException("Backend host is invalid");
        }
        if (backend.getPort() < 1 || backend.getPort() > 65535) {
            throw new InvalidBackendException("Backend port must be between 1 and 65535");
        }
        if (backend.getWeight() < 1 || backend.getWeight() > 1000) {
            throw new InvalidBackendException("Backend weight must be between 1 and 1000");
        }
    }

    public synchronized BackendServer remove(String id) {
        BackendServer removed = backends.remove(id);
        if (removed == null) {
            throw new BackendNotFoundException("Backend '" + id + "' was not found");
        }
        eventLog.info(EventType.BACKEND_REMOVED, id, null,
                "Backend " + removed.getName() + " removed from the registry");
        return removed;
    }

    public BackendServer get(String id) {
        BackendServer backend = backends.get(id);
        if (backend == null) {
            throw new BackendNotFoundException("Backend '" + id + "' was not found");
        }
        return backend;
    }

    public boolean contains(String id) {
        return backends.containsKey(id);
    }

    /** All backends in a stable order (id ascending). */
    public List<BackendServer> getAll() {
        List<BackendServer> all = new ArrayList<>(backends.values());
        all.sort(Comparator.comparing(BackendServer::getId));
        return all;
    }

    /** Only HEALTHY + enabled backends, in a stable order. */
    public List<BackendServer> getEligible() {
        List<BackendServer> eligible = new ArrayList<>();
        for (BackendServer backend : backends.values()) {
            if (backend.isEligible()) {
                eligible.add(backend);
            }
        }
        eligible.sort(Comparator.comparing(BackendServer::getId));
        return eligible;
    }

    public int size() {
        return backends.size();
    }

    public int eligibleCount() {
        int count = 0;
        for (BackendServer backend : backends.values()) {
            if (backend.isEligible()) {
                count++;
            }
        }
        return count;
    }

    public synchronized HealthTransition setEnabled(String id, boolean enabled) {
        BackendServer backend = get(id);
        HealthTransition transition = backend.setEnabled(enabled, System.currentTimeMillis());
        if (transition != null) {
            if (enabled) {
                eventLog.info(EventType.BACKEND_ENABLED, id, null,
                        "Backend " + backend.getName() + " enabled; waiting for health checks");
            } else {
                eventLog.info(EventType.BACKEND_DISABLED, id, null,
                        "Backend " + backend.getName() + " disabled; it will not receive traffic");
            }
        }
        return transition;
    }
}
