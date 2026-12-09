package com.netroute.model;

/**
 * One observed health check result. Kept in a bounded history per backend so the
 * dashboard can draw latency trends without storing unbounded data.
 */
public record HealthSample(long timestampEpochMs, boolean success, long latencyMs) {
}
