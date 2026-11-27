package io.github.q7nm.spark.peer;

import io.github.q7nm.spark.network.ConnectionManager;
import io.github.q7nm.spark.network.PeerConnection;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class PeerManager {

    private final ConnectionManager connectionManager;

    private final Map<String, PeerConnection> connections = new ConcurrentHashMap<>();

    public PeerManager(ConnectionManager connectionManager) {
        if (connectionManager == null) {
            throw new IllegalArgumentException("Connection manager must not be null");
        }

        this.connectionManager = connectionManager;
    }

    public void registerAuthenticatedPeer(
            String peerId,
            PeerConnection connection) {
        if (peerId == null || peerId.isBlank()) {
            throw new IllegalArgumentException("Peer ID must not be empty");
        }

        if (connection == null || connection.isClosed()) {
            throw new IllegalArgumentException("Connection is not available");
        }

        PeerConnection existing = connections.putIfAbsent(peerId, connection);

        if (existing != null) {
            throw new IllegalStateException("Peer is already connected");
        }

        connection.setCloseHandler(closedConnection -> connections.remove(peerId, closedConnection));

        connectionManager.addConnection(connection);
    }

    public Optional<PeerConnection> getConnection(String peerId) {
        if (peerId == null || peerId.isBlank()) {
            return Optional.empty();
        }

        return Optional.ofNullable(connections.get(peerId));
    }

    public Optional<String> findPeerId(PeerConnection connection) {
        if (connection == null) {
            return Optional.empty();
        }

        return connections.entrySet().stream()
                .filter(entry -> entry.getValue() == connection)
                .map(Map.Entry::getKey)
                .findFirst();
    }

    public void unregisterConnection(PeerConnection connection) {
        findPeerId(connection).ifPresent(this::unregisterPeer);
    }

    public boolean isConnected(String peerId) {
        return peerId != null && connections.containsKey(peerId);
    }

    public Set<String> getConnectedPeerIds() {
        return Set.copyOf(connections.keySet());
    }

    public int getConnectedPeerCount() {
        return connections.size();
    }

    public void unregisterPeer(String peerId) {
        if (peerId == null || peerId.isBlank()) {
            return;
        }

        PeerConnection connection = connections.remove(peerId);

        if (connection != null) {
            connectionManager.removeConnection(connection);
            connection.close();
        }
    }

    public void closeAll() {
        for (String peerId : connections.keySet()) {
            unregisterPeer(peerId);
        }
    }
}