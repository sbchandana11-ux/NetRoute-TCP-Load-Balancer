package com.netroute.model;

/** Lifecycle state of a backend server from NetRoute's point of view. */
public enum BackendState {
    /** Passing health checks and eligible to receive new connections. */
    HEALTHY,
    /** Failed the configured number of checks and excluded from routing. */
    UNHEALTHY,
    /** Responding again but has not yet met the recovery threshold. */
    RECOVERING,
    /** Administratively disabled; never selected and never health-checked. */
    DISABLED
}
