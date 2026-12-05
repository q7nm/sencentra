package io.github.q7nm.sencentra.files.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.files.transit.FileRouteRefusal;
import io.github.q7nm.sencentra.protocol.Packet;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

public final class FileAttemptTracker {

    private static final int MAX_PENDING = 1024;
    private static final long TTL = TimeUnit.SECONDS.toNanos(30);
    private final Map<Key, Pending> pending = new HashMap<>();
    private final LongSupplier clock;

    private record Key(String transferId, int index) {
    }

    public record Pending(FileRouteRefusal.Attempt attempt, int nextChunk, long retryAt, long expiresAt) {
    }

    public record Accepted(Pending pending, String relayId, FileRouteRefusal.Reason reason) {
    }

    public FileAttemptTracker() {
        this(System::nanoTime);
    }

    FileAttemptTracker(LongSupplier clock) {
        this.clock = clock;
    }

    public synchronized Pending register(FileRouteRefusal.Attempt attempt, int nextChunk, long retryAt) {
        long now = clock.getAsLong();
        pending.values().removeIf(value -> now - value.expiresAt() >= TimeUnit.MINUTES.toNanos(5));
        if (pending.size() >= MAX_PENDING)
            pending.values().removeIf(value -> now - value.expiresAt() >= 0);
        var key = new Key(attempt.transferId(), attempt.index());
        if (!pending.containsKey(key) && pending.size() >= MAX_PENDING)
            return null;
        Pending value = new Pending(attempt, nextChunk, retryAt, now + TTL);
        pending.put(key, value);
        return value;
    }

    public synchronized Accepted accept(Packet packet, ObjectMapper mapper) throws Exception {
        var payload = FileRouteRefusal.read(packet, mapper);
        var key = new Key(payload.transferId(), payload.index());
        Pending value = pending.get(key);
        if (value == null || clock.getAsLong() - value.expiresAt() >= 0
                || !FileRouteRefusal.verifies(packet, payload, value.attempt()))
            return null;
        pending.remove(key);
        return new Accepted(value, packet.sourceId(), payload.reason());
    }

    public synchronized Pending takeDue(String transferId, int nextChunk, long nowMillis) {
        Pending value = find(transferId, nextChunk);
        if (value == null || value.retryAt() > nowMillis)
            return null;
        discard(value);
        return value;
    }

    public synchronized void discard(Pending value) {
        if (value != null)
            pending.remove(new Key(value.attempt().transferId(), value.attempt().index()), value);
    }

    synchronized int pendingInWindow(String transferId, long retryAt) {
        return (int) pending.values().stream()
                .filter(value -> value.attempt().transferId().equals(transferId) && value.retryAt() == retryAt)
                .count();
    }

    synchronized void discardTransfer(String transferId) {
        pending.keySet().removeIf(key -> key.transferId().equals(transferId));
    }

    public synchronized void acknowledged(String transferId, int nextChunk) {
        discard(find(transferId, nextChunk));
    }

    private Pending find(String transferId, int nextChunk) {
        Pending value = pending.get(new Key(transferId, nextChunk));
        if (value != null && value.nextChunk() == nextChunk)
            return value;
        Pending finish = pending.get(new Key(transferId, -1));
        return finish != null && finish.nextChunk() == nextChunk ? finish : null;
    }
}
