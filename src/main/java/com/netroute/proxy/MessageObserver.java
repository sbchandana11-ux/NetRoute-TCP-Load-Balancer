package com.netroute.proxy;

import com.netroute.metrics.MetricsCollector;
import com.netroute.model.BackendServer;
import com.netroute.model.ConnectionRecord;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Observes the optional newline-delimited demo protocol without changing the bytes
 * that are forwarded.
 *
 * <p>Every {@code '\n'} from the client is treated as one request start; every
 * {@code '\n'} from the backend completes the oldest outstanding request, producing
 * one real round-trip-time sample. This only works for line-based, in-order
 * request/response protocols (which is exactly what the demo backends speak). For
 * arbitrary binary traffic the observer can be disabled with
 * {@code netroute.proxy.message-tracking-enabled=false}; forwarding is unaffected
 * either way.</p>
 */
public class MessageObserver {

    private static final int MAX_OUTSTANDING = 1000;

    private final boolean enabled;
    private final BackendServer backend;
    private final MetricsCollector metrics;
    private final ConnectionRecord record;
    private final Deque<Long> requestNanos = new ArrayDeque<>();

    public MessageObserver(boolean enabled, BackendServer backend, MetricsCollector metrics,
                           ConnectionRecord record) {
        this.enabled = enabled;
        this.backend = backend;
        this.metrics = metrics;
        this.record = record;
    }

    public void observeClientBytes(byte[] buffer, int length) {
        if (!enabled) {
            return;
        }
        int newlines = countNewlines(buffer, length);
        if (newlines == 0) {
            return;
        }
        long now = System.nanoTime();
        synchronized (requestNanos) {
            for (int i = 0; i < newlines; i++) {
                requestNanos.addLast(now);
                while (requestNanos.size() > MAX_OUTSTANDING) {
                    requestNanos.removeFirst();
                }
            }
        }
        metrics.recordClientMessages(newlines);
        record.incrementClientMessages(newlines);
    }

    public void observeBackendBytes(byte[] buffer, int length) {
        if (!enabled) {
            return;
        }
        int newlines = countNewlines(buffer, length);
        if (newlines == 0) {
            return;
        }
        metrics.recordBackendMessages(newlines);
        record.incrementBackendMessages(newlines);
        long now = System.nanoTime();
        synchronized (requestNanos) {
            for (int i = 0; i < newlines; i++) {
                Long requestTime = requestNanos.pollFirst();
                if (requestTime != null) {
                    backend.recordResponseLatencyMicros((now - requestTime) / 1000);
                }
            }
        }
    }

    private int countNewlines(byte[] buffer, int length) {
        int count = 0;
        for (int i = 0; i < length; i++) {
            if (buffer[i] == '\n') {
                count++;
            }
        }
        return count;
    }
}
