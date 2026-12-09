package com.netroute.events;

/** One structured system event. {@code backendId} and {@code connectionId} may be null. */
public record SystemEvent(long id,
                          long timestampEpochMs,
                          EventType type,
                          EventSeverity severity,
                          String backendId,
                          Long connectionId,
                          String message) {
}
