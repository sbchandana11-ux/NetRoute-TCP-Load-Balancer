package com.netroute.model;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * One client connection handled by NetRoute. Counters are updated from both relay
 * directions concurrently.
 */
public class ConnectionRecord {

    public enum Status {
        CONNECTING,
        ACTIVE,
        COMPLETED,
        FAILED,
        REJECTED
    }

    private final long id;
    private final String clientAddress;
    private final long startedAtEpochMs;

    private volatile String backendId;
    private volatile String backendName;
    private volatile String backendAddress;
    private volatile Status status = Status.CONNECTING;
    private volatile long endedAtEpochMs;
    private volatile String detail;

    private final LongAdder bytesToBackend = new LongAdder();
    private final LongAdder bytesToClient = new LongAdder();
    private final AtomicLong clientMessages = new AtomicLong();
    private final AtomicLong backendMessages = new AtomicLong();

    public ConnectionRecord(long id, String clientAddress) {
        this.id = id;
        this.clientAddress = clientAddress;
        this.startedAtEpochMs = System.currentTimeMillis();
    }

    public long getId() {
        return id;
    }

    public String getClientAddress() {
        return clientAddress;
    }

    public String getBackendId() {
        return backendId;
    }

    public String getBackendName() {
        return backendName;
    }

    public String getBackendAddress() {
        return backendAddress;
    }

    public long getStartedAtEpochMs() {
        return startedAtEpochMs;
    }

    public long getEndedAtEpochMs() {
        return endedAtEpochMs;
    }

    public Status getStatus() {
        return status;
    }

    public String getDetail() {
        return detail;
    }

    public void setBackend(BackendServer backend) {
        this.backendId = backend.getId();
        this.backendName = backend.getName();
        this.backendAddress = backend.getAddress();
    }

    public void markActive() {
        this.status = Status.ACTIVE;
    }

    public void finish(Status finalStatus, String finalDetail) {
        this.detail = finalDetail;
        this.endedAtEpochMs = System.currentTimeMillis();
        this.status = finalStatus;
    }

    public void addBytesToBackend(long bytes) {
        bytesToBackend.add(bytes);
    }

    public void addBytesToClient(long bytes) {
        bytesToClient.add(bytes);
    }

    public void incrementClientMessages(long count) {
        clientMessages.addAndGet(count);
    }

    public void incrementBackendMessages(long count) {
        backendMessages.addAndGet(count);
    }

    public long getBytesToBackend() {
        return bytesToBackend.sum();
    }

    public long getBytesToClient() {
        return bytesToClient.sum();
    }

    public long getClientMessages() {
        return clientMessages.get();
    }

    public long getBackendMessages() {
        return backendMessages.get();
    }

    public long durationMs(long nowEpochMs) {
        long end = endedAtEpochMs > 0 ? endedAtEpochMs : nowEpochMs;
        return Math.max(0, end - startedAtEpochMs);
    }

    public ConnectionSnapshot snapshot(long nowEpochMs) {
        return new ConnectionSnapshot(
                id,
                clientAddress,
                backendId,
                backendName,
                backendAddress,
                status.name(),
                startedAtEpochMs,
                endedAtEpochMs,
                durationMs(nowEpochMs),
                bytesToBackend.sum(),
                bytesToClient.sum(),
                clientMessages.get(),
                backendMessages.get(),
                detail);
    }
}
