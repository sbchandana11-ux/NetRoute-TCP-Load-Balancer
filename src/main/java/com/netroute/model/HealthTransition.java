package com.netroute.model;

/**
 * Describes a state change caused by a health check. {@code null} transitions are
 * represented by a {@code null} return value from the backend methods.
 */
public record HealthTransition(BackendState previous, BackendState current, String reason) {
}
