package io.github.q7nm.sencentra.messaging.typing;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

public final class TypingState {

    public static final long TTL_MILLIS = 6_000;
    public static final long FUTURE_TOLERANCE_MILLIS = 2_000;
    private static final int MAX_PEERS = 1024;

    private record Entry(long timestamp, long activeUntil, long forgetAfter) {
    }

    private final Map<String, Entry> entries = new HashMap<>();

    public synchronized boolean receive(String peerId, long timestamp, boolean active, long now) {
        if (peerId == null || !NodeIdentity.isCanonicalId(peerId)
                || timestamp <= now - TTL_MILLIS || timestamp > now + FUTURE_TOLERANCE_MILLIS) {
            return false;
        }
        boolean expired = expire(now);
        Entry old = entries.get(peerId);
        if (old != null && timestamp <= old.timestamp())
            return expired;
        if (old == null && entries.size() >= MAX_PEERS)
            return expired;
        boolean wasActive = old != null && old.activeUntil() > now;
        long activeUntil = active ? Math.min(timestamp + TTL_MILLIS, now + TTL_MILLIS) : 0;
        entries.put(peerId, new Entry(timestamp, activeUntil,
                Math.max(timestamp + TTL_MILLIS, now + TTL_MILLIS)));
        return expired || wasActive != active;
    }

    public synchronized boolean expire(long now) {
        boolean changed = false;
        var iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            Entry value = entry.getValue();
            if (value.activeUntil() != 0 && value.activeUntil() <= now) {
                changed = true;
                entry.setValue(new Entry(value.timestamp(), 0, value.forgetAfter()));
            }
            if (value.forgetAfter() <= now)
                iterator.remove();
        }
        return changed;
    }

    public synchronized Set<String> activePeers(long now) {
        return entries.entrySet().stream().filter(entry -> entry.getValue().activeUntil() > now)
                .map(nonnullValue -> Objects.requireNonNull(nonnullValue).getKey())
                .collect(Collectors.toUnmodifiableSet());
    }

    public synchronized boolean clearPeer(String peerId) {
        Entry old = entries.get(peerId);
        if (old == null || old.activeUntil() == 0)
            return false;
        entries.put(peerId, new Entry(old.timestamp(), 0, old.forgetAfter()));
        return true;
    }

    public synchronized void clear() {
        entries.clear();
    }
}
