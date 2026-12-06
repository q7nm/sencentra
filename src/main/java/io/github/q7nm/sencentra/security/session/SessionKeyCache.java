package io.github.q7nm.sencentra.security.session;

import java.util.LinkedHashMap;
import java.util.Optional;

final class SessionKeyCache {

    private final LinkedHashMap<String, SessionKeys> sessions = new LinkedHashMap<>(16, 0.75f, true);
    private final int limit;

    SessionKeyCache(int limit) {
        if (limit < 1)
            throw new IllegalArgumentException("Invalid session cache limit");
        this.limit = limit;
    }

    synchronized Optional<SessionKeys> find(String peer) {
        SessionKeys keys = sessions.get(peer);
        return keys == null ? Optional.empty() : Optional.of(keys.copy());
    }

    synchronized boolean contains(String peer) {
        return sessions.get(peer) != null;
    }

    synchronized void install(String peer, SessionKeys keys) {
        if (!sessions.containsKey(peer) && sessions.size() >= limit) {
            var evicted = sessions.pollFirstEntry();
            if (evicted != null)
                evicted.getValue().close();
        }
        SessionKeys previous = sessions.put(peer, keys);
        if (previous != null && previous != keys)
            previous.close();
    }

    synchronized void clear() {
        for (SessionKeys keys : sessions.values())
            keys.close();
        sessions.clear();
    }
}
