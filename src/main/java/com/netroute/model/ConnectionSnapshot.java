package com.netroute.model;

/** Immutable view of a connection for the REST API. */
public record ConnectionSnapshot(long id,
                                 String clientAddress,
                                 String backendId,
                                 String backendName,
                                 String backendAddress,
                                 String status,
                                 long startedAtEpochMs,
                                 long endedAtEpochMs,
                                 long durationMs,
                                 long bytesToBackend,
                                 long bytesToClient,
                                 long clientMessages,
                                 long backendMessages,
                                 String detail) {
}
