package io.github.q7nm.spark.files.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.files.transit.FileRouteRefusal;
import io.github.q7nm.spark.protocol.Packet;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

public final class FileAttemptTracker {

    private static final int MAX_PENDING = 1024;
    private static final long TTL = TimeUnit.SECONDS.toNanos(30);
    private final Map<String, Pending> pending = new HashMap<>();
    private final LongSupplier clock;

    public record Pending(FileRouteRefusal.Attempt attempt, int nextChunk, long retryAt, long expiresAt) {}

    public FileAttemptTracker() { this(System::nanoTime); }

    FileAttemptTracker(LongSupplier clock) { this.clock = clock; }

    public synchronized Pending register(FileRouteRefusal.Attempt attempt, int nextChunk, long retryAt) {
        long now = clock.getAsLong();
        pending.values().removeIf(value -> now - value.expiresAt() >= 0);
        if (!pending.containsKey(attempt.transferId()) && pending.size() >= MAX_PENDING) return null;
        Pending value = new Pending(attempt, nextChunk, retryAt, now + TTL);
        pending.put(attempt.transferId(), value);
        return value;
    }

    public synchronized Pending accept(Packet packet, ObjectMapper mapper) throws Exception {
        var payload = FileRouteRefusal.read(packet, mapper);
        Pending value = pending.get(payload.transferId());
        if (value == null || clock.getAsLong() - value.expiresAt() >= 0
                || !FileRouteRefusal.verifies(packet, payload, value.attempt())) return null;
        pending.remove(payload.transferId());
        return value;
    }

    public synchronized void discard(Pending value) {
        if (value != null) pending.remove(value.attempt().transferId(), value);
    }

    public synchronized void acknowledged(String transferId, int nextChunk) {
        Pending value = pending.get(transferId);
        if (value != null && value.nextChunk() == nextChunk) pending.remove(transferId);
    }
}
