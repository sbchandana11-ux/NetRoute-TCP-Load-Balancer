package com.netroute.balancing;

/** Load-balancing algorithms supported by NetRoute. */
public enum AlgorithmType {
    ROUND_ROBIN("Round Robin"),
    LEAST_CONNECTIONS("Least Connections"),
    ADAPTIVE("Adaptive");

    private final String displayName;

    AlgorithmType(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
