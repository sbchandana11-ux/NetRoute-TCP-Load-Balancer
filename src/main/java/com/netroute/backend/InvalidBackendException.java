package com.netroute.backend;

/** Thrown when a backend definition fails validation. Maps to HTTP 400. */
public class InvalidBackendException extends RuntimeException {
    public InvalidBackendException(String message) {
        super(message);
    }
}
