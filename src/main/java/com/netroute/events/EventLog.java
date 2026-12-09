package com.netroute.events;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded in-memory event log plus SLF4J file logging.
 *
 * <p>Only safe, human-readable messages are exposed through the REST API. Stack
 * traces are never sent to the dashboard.</p>
 */
@Component
public class EventLog {

    private static final Logger log = LoggerFactory.getLogger("NETROUTE.EVENT");
    private static final int CAPACITY = 500;

    private final AtomicLong sequence = new AtomicLong();
    private final Deque<SystemEvent> events = new ArrayDeque<>(CAPACITY);

    public void info(EventType type, String backendId, Long connectionId, String message) {
        record(type, EventSeverity.INFO, backendId, connectionId, message);
    }

    public void warn(EventType type, String backendId, Long connectionId, String message) {
        record(type, EventSeverity.WARN, backendId, connectionId, message);
    }

    public void error(EventType type, String backendId, Long connectionId, String message) {
        record(type, EventSeverity.ERROR, backendId, connectionId, message);
    }

    private void record(EventType type, EventSeverity severity, String backendId,
                        Long connectionId, String message) {
        SystemEvent event = new SystemEvent(
                sequence.incrementAndGet(),
                System.currentTimeMillis(),
                type,
                severity,
                backendId,
                connectionId,
                message);
        synchronized (events) {
            events.addLast(event);
            while (events.size() > CAPACITY) {
                events.removeFirst();
            }
        }
        // File/console log: structured key=value pairs, no sensitive payloads.
        String line = "type={} backend={} connection={} message={}";
        switch (severity) {
            case ERROR -> log.error(line, type, backendId, connectionId, message);
            case WARN -> log.warn(line, type, backendId, connectionId, message);
            default -> log.info(line, type, backendId, connectionId, message);
        }
    }

    /** Returns the newest events first. */
    public List<SystemEvent> recent(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, CAPACITY));
        List<SystemEvent> snapshot;
        synchronized (events) {
            snapshot = new ArrayList<>(events);
        }
        List<SystemEvent> result = new ArrayList<>(Math.min(safeLimit, snapshot.size()));
        for (int i = snapshot.size() - 1; i >= 0 && result.size() < safeLimit; i--) {
            result.add(snapshot.get(i));
        }
        return result;
    }

    public int size() {
        synchronized (events) {
            return events.size();
        }
    }
}
