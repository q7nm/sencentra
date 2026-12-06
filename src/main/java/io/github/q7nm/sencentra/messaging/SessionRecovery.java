package io.github.q7nm.sencentra.messaging;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.network.metrics.TokenBucket;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Bounded, process-local correlation and admission for session recovery hints.
 */
final class SessionRecovery {
    private static final long PEER_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(5);
    private final LinkedHashMap<String, Attempt> attempts = new LinkedHashMap<>();
    private final Budget outgoing = new Budget();
    private final Budget incoming = new Budget();

    record Attempt(String peer, byte[] hash, long retryAt) {
        Attempt {
            hash = hash.clone();
        }

        @Override
        public byte[] hash() {
            return hash.clone();
        }
    }

    static byte[] hash(byte[] ciphertext) throws NoSuchAlgorithmException {
        return MessageDigest.getInstance("SHA-256").digest(ciphertext);
    }

    synchronized void remember(String id, String peer, byte[] hash, long retryAt) {
        attempts.remove(id);
        if (attempts.size() >= NetworkLimits.MAX_QUEUED_MESSAGES)
            attempts.pollFirstEntry();
        attempts.put(id, new Attempt(peer, hash, retryAt));
    }

    synchronized Optional<Attempt> find(String id, String peer, byte[] hash, long now) {
        Attempt attempt = attempts.get(id);
        if (attempt == null || attempt.retryAt() <= now || !attempt.peer().equals(peer)
                || !MessageDigest.isEqual(attempt.hash(), hash))
            return Optional.empty();
        return Optional.of(attempt);
    }

    synchronized boolean claim(String id, Attempt expected, long now) {
        if (attempts.get(id) != expected || expected.retryAt() <= now || !incoming.admit(expected.peer()))
            return false;
        attempts.remove(id);
        return true;
    }

    synchronized void forget(String id) {
        attempts.remove(id);
    }

    boolean allowNotice(String peer) {
        return outgoing.admit(peer);
    }

    private static final class Budget {
        private final TokenBucket global = new TokenBucket(16, 4);
        private final LinkedHashMap<String, Long> peers = new LinkedHashMap<>();

        synchronized boolean admit(String peer) {
            long now = System.nanoTime();
            while (!peers.isEmpty() && now - peers.firstEntry().getValue() >= 0)
                peers.pollFirstEntry();
            if (peers.containsKey(peer) || peers.size() >= NetworkLimits.MAX_GOSSIP_PEERS || !global.tryConsume(1))
                return false;
            peers.put(peer, now + PEER_COOLDOWN_NANOS);
            return true;
        }
    }
}
