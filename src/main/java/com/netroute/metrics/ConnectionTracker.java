package com.netroute.metrics;

import com.netroute.model.ConnectionRecord;
import com.netroute.model.ConnectionSnapshot;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks live and recently finished connections for the dashboard.
 * Active connections are keyed by connection id; the most recent 200 completed
 * connections are retained.
 */
@Component
public class ConnectionTracker {

    private static final int RECENT_CAPACITY = 200;

    private final AtomicLong nextId = new AtomicLong();
    private final ConcurrentHashMap<Long, ConnectionRecord> active = new ConcurrentHashMap<>();
    private final Deque<ConnectionRecord> recent = new ArrayDeque<>(RECENT_CAPACITY);

    public ConnectionRecord create(String clientAddress) {
        ConnectionRecord record = new ConnectionRecord(nextId.incrementAndGet(), clientAddress);
        active.put(record.getId(), record);
        return record;
    }

    public void complete(ConnectionRecord record, ConnectionRecord.Status status, String detail) {
        record.finish(status, detail);
        active.remove(record.getId());
        synchronized (recent) {
            recent.addFirst(record);
            while (recent.size() > RECENT_CAPACITY) {
                recent.removeLast();
            }
        }
    }

    public int getActiveCount() {
        return active.size();
    }

    public List<ConnectionSnapshot> activeSnapshots() {
        long now = System.currentTimeMillis();
        List<ConnectionSnapshot> result = new ArrayList<>();
        for (ConnectionRecord record : active.values()) {
            result.add(record.snapshot(now));
        }
        result.sort((a, b) -> Long.compare(b.startedAtEpochMs(), a.startedAtEpochMs()));
        return result;
    }

    public List<ConnectionSnapshot> recentSnapshots(int limit) {
        long now = System.currentTimeMillis();
        int safeLimit = Math.max(1, Math.min(limit, RECENT_CAPACITY));
        List<ConnectionSnapshot> result = new ArrayList<>();
        synchronized (recent) {
            for (ConnectionRecord record : recent) {
                if (result.size() >= safeLimit) {
                    break;
                }
                result.add(record.snapshot(now));
            }
        }
        return result;
    }

    /** Used by graceful shutdown to close every socket still proxied by NetRoute. */
    public List<ConnectionRecord> activeRecords() {
        return new ArrayList<>(active.values());
    }

    public void clear() {
        active.clear();
        synchronized (recent) {
            recent.clear();
        }
    }
}
