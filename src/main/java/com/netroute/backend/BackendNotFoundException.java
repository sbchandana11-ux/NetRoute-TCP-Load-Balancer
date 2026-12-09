package com.netroute.backend;

/** Thrown when a backend id does not exist. Maps to HTTP 404. */
public class BackendNotFoundException extends RuntimeException {
    public BackendNotFoundException(String message) {
        super(message);
    }
}
