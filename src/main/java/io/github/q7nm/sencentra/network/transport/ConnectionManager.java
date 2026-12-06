package io.github.q7nm.sencentra.network.transport;

import io.github.q7nm.sencentra.network.metrics.TokenBucket;

import io.github.q7nm.sencentra.config.NetworkLimits;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class ConnectionManager implements AutoCloseable {

    private final Set<PeerConnection> connections = ConcurrentHashMap.newKeySet();

    private final TokenBucket globalAttempts;
    private final Map<InetAddress, Admission> admissions = new HashMap<>();
    private boolean closed;

    public ConnectionManager() {
        this(new TokenBucket(NetworkLimits.GLOBAL_CONNECT_BURST, NetworkLimits.GLOBAL_CONNECTS_PER_SECOND));
    }

    ConnectionManager(TokenBucket globalAttempts) {
        this.globalAttempts = Objects.requireNonNull(globalAttempts);
    }

    public synchronized void addConnection(PeerConnection connection) {
        if (connection == null) {
            throw new IllegalArgumentException("Connection must not be null");
        }

        if (!connection.isOpen()) {
            throw new IllegalStateException("Connection is not open");
        }

        if (closed) {
            throw new IllegalStateException("Connection manager is closed");
        }

        if (connections.contains(connection))
            return;
        connections.removeIf(existing -> !existing.isOpen());

        if (connections.size() >= NetworkLimits.MAX_CONNECTIONS) {
            throw new IllegalStateException("Connection limit reached");
        }

        long sameAddress = connections.stream()
                .filter(existing -> existing.remoteIpAddress()
                        .equals(connection.remoteIpAddress()))
                .count();

        if (sameAddress >= NetworkLimits.MAX_CONNECTIONS_PER_IP) {
            throw new IllegalStateException("Connection limit for remote IP reached");
        }

        if (!connection.isOutbound() && !admitIncoming(connection.remoteIpAddress())) {
            throw new IllegalStateException("Incoming connection rate limit exceeded");
        }

        connections.add(connection);
    }

    private boolean admitIncoming(InetAddress address) {
        long now = System.nanoTime();
        long idle = TimeUnit.MILLISECONDS.toNanos(
                NetworkLimits.RATE_LIMIT_IDLE_MILLIS);
        Admission admission = admissions.get(address);
        if (admission == null) {
            if (admissions.size() >= NetworkLimits.MAX_RATE_LIMIT_ADDRESSES) {
                admissions.entrySet().removeIf(entry -> now - entry.getValue().lastSeen >= idle);
                if (admissions.size() >= NetworkLimits.MAX_RATE_LIMIT_ADDRESSES)
                    return false;
            }
            if (!globalAttempts.tryConsume(1))
                return false;
            admission = new Admission();
            admission.lastSeen = now;
            admissions.put(address, admission);
            return admission.bucket.tryConsume(1);
        }
        admission.lastSeen = now;

        return admission.bucket.tryConsume(1) && globalAttempts.tryConsume(1);
    }

    private static final class Admission {

        private final TokenBucket bucket = new TokenBucket(
                NetworkLimits.INBOUND_CONNECT_BURST, NetworkLimits.INBOUND_CONNECTS_PER_SECOND);
        private long lastSeen;
    }

    public synchronized void removeExpiredAdmissions() {
        long now = System.nanoTime();
        long idle = TimeUnit.MILLISECONDS.toNanos(
                NetworkLimits.RATE_LIMIT_IDLE_MILLIS);
        admissions.entrySet().removeIf(entry -> now - entry.getValue().lastSeen >= idle);
    }

    public void removeConnection(PeerConnection connection) {
        if (connection != null) {
            connections.remove(connection);
        }
    }

    public List<PeerConnection> getConnections() {
        connections.removeIf(connection -> !connection.isOpen());
        return List.copyOf(connections);
    }

    public int getConnectionCount() {
        return getConnections().size();
    }

    public void closeAll() {
        List<PeerConnection> snapshot;
        synchronized (this) {
            closed = true;
            snapshot = List.copyOf(connections);
        }

        for (PeerConnection connection : snapshot) {
            connection.close();
        }

        connections.clear();
    }

    @Override
    public void close() {
        closeAll();
    }
}
