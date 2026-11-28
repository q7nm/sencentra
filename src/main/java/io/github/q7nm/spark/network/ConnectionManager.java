package io.github.q7nm.spark.network;

import io.github.q7nm.spark.config.NetworkLimits;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class ConnectionManager implements AutoCloseable {

    private final Set<PeerConnection> connections = ConcurrentHashMap.newKeySet();

    private boolean closed;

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

        if (connections.contains(connection)) return;
        connections.removeIf(existing -> !existing.isOpen());

        if (connections.size() >= NetworkLimits.MAX_CONNECTIONS) {
            throw new IllegalStateException("Connection limit reached");
        }

        long sameAddress = connections.stream()
                .filter(existing -> existing.getSocket().getInetAddress()
                        .equals(connection.getSocket().getInetAddress()))
                .count();

        if (sameAddress >= NetworkLimits.MAX_CONNECTIONS_PER_IP) {
            throw new IllegalStateException("Connection limit for remote IP reached");
        }

        connections.add(connection);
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
