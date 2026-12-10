package io.github.q7nm.sencentra.security.session;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

final class SessionKeyCache {

    private static final long RECEIVE_GRACE = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_RETIRED_KEYS = 2;

    private final LinkedHashMap<String, Entry> sessions = new LinkedHashMap<>(16, 0.75f, true);
    private final int limit;

    SessionKeyCache(int limit) {
        if (limit < 1)
            throw new IllegalArgumentException("Invalid session cache limit");
        this.limit = limit;
    }

    synchronized Optional<SessionKeys> find(String peer) {
        Entry entry = sessions.get(peer);
        return entry == null ? Optional.empty() : Optional.of(entry.current.copy());
    }

    synchronized List<byte[]> receiveKeys(String peer) {
        Entry entry = sessions.get(peer);
        if (entry == null)
            return new ArrayList<>();
        entry.expire(System.nanoTime());
        List<byte[]> keys = new ArrayList<>();
        keys.add(entry.current.receiveKey());
        for (RetiredKey retired : entry.retired)
            keys.add(retired.key().clone());
        return keys;
    }

    synchronized boolean contains(String peer) {
        return sessions.get(peer) != null;
    }

    synchronized void install(String peer, SessionKeys keys) {
        Entry entry = sessions.get(peer);
        if (entry == null) {
            if (sessions.size() >= limit) {
                var evicted = sessions.pollFirstEntry();
                if (evicted != null)
                    evicted.getValue().close();
            }
            sessions.put(peer, new Entry(keys));
        } else if (entry.current != keys) {
            long now = System.nanoTime();
            entry.retain(entry.current.receiveKey(), now);
            entry.current.close();
            entry.current = keys;
        }
    }

    synchronized void retainReceiveKey(String peer, byte[] key) {
        Entry entry = sessions.get(peer);
        if (entry == null)
            Arrays.fill(key, (byte) 0);
        else
            entry.retain(key, System.nanoTime());
    }

    synchronized void expire(long now) {
        sessions.values().forEach(entry -> entry.expire(now));
    }

    synchronized void clear() {
        sessions.values().forEach(entry -> Objects.requireNonNull(entry).close());
        sessions.clear();
    }

    private static final class Entry implements AutoCloseable {

        private SessionKeys current;
        private final ArrayDeque<RetiredKey> retired = new ArrayDeque<>();

        Entry(SessionKeys current) {
            this.current = current;
        }

        void retain(byte[] key, long now) {
            expire(now);
            while (retired.size() >= MAX_RETIRED_KEYS)
                retired.removeLast().close();
            retired.addFirst(new RetiredKey(key, now + RECEIVE_GRACE));
        }

        void expire(long now) {
            while (!retired.isEmpty() && now - retired.getLast().expiresAt() >= 0)
                retired.removeLast().close();
        }

        @Override
        public void close() {
            current.close();
            retired.forEach(key -> Objects.requireNonNull(key).close());
            retired.clear();
        }
    }

    private record RetiredKey(byte[] key, long expiresAt) implements AutoCloseable {

        @Override
        public void close() {
            Arrays.fill(key, (byte) 0);
        }
    }
}
