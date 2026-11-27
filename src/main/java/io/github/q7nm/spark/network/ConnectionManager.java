package io.github.q7nm.spark.network;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class ConnectionManager implements AutoCloseable {

    private final Set<PeerConnection> connections = ConcurrentHashMap.newKeySet();

    public void addConnection(PeerConnection connection) {
        if (connection == null) {
            throw new IllegalArgumentException("Connection must not be null");
        }

        if (!connection.isOpen()) {
            throw new IllegalStateException("Connection is not open");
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
        for (PeerConnection connection : connections) {
            connection.close();
        }

        connections.clear();
    }

    @Override
    public void close() {
        closeAll();
    }
}
