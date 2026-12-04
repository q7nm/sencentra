package io.github.q7nm.sencentra.peer;

import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.network.transport.PeerConnection;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

public class PeerManager {

    private final ConnectionManager connectionManager;
    private final String localNodeId;

    private final Map<String, PeerConnection> connections = new ConcurrentHashMap<>();

    public PeerManager(ConnectionManager connectionManager, String localNodeId) {
        if (connectionManager == null) {
            throw new IllegalArgumentException("Connection manager must not be null");
        }

        this.connectionManager = connectionManager;
        this.localNodeId = Objects.requireNonNull(localNodeId);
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

        boolean preferOutbound = localNodeId.compareTo(peerId) < 0;
        var displaced = new AtomicReference<PeerConnection>();

        PeerConnection selected = connections.compute(peerId, (id, existing) -> {
            if (connection.isClosed()) {
                return existing;
            }
            if (existing == null || existing.isClosed()) {
                displaced.set(existing);
                return connection;
            }
            if (connection.isOutbound() == preferOutbound
                    && existing.isOutbound() != preferOutbound) {
                displaced.set(existing);
                return connection;
            }
            return existing;
        });

        if (selected != connection) {
            throw new IllegalStateException("Peer is already connected");
        }

        PeerConnection previous = displaced.get();
        if (previous != null) {
            connectionManager.removeConnection(previous);
            previous.close();
        }

        if (connection.isClosed()) {
            unregisterConnection(peerId, connection);
            throw new IllegalStateException("Connection was closed during authentication");
        }
    }

    public Optional<PeerConnection> getConnection(String peerId) {
        if (peerId == null || peerId.isBlank()) {
            return Optional.empty();
        }

        return Optional.ofNullable(connections.get(peerId))
                .filter(connection -> !connection.isClosed());
    }

    public Optional<String> findPeerId(PeerConnection connection) {
        if (connection == null) {
            return Optional.empty();
        }

        return connections.entrySet().stream()
                .filter(entry -> entry.getValue() == connection)
                .map(nonnullValue -> Objects.requireNonNull(nonnullValue).getKey())
                .findFirst();
    }

    public void unregisterConnection(PeerConnection connection) {
        findPeerId(connection).ifPresent(peerId -> {
            if (unregisterConnection(peerId, connection)) {
                connection.close();
            }
        });
    }

    public boolean unregisterConnection(String peerId, PeerConnection connection) {
        connectionManager.removeConnection(connection);
        return connections.remove(peerId, connection);
    }

    public boolean isConnected(String peerId) {
        return getConnection(peerId).isPresent();
    }

    public Set<String> getConnectedPeerIds() {
        return connections.entrySet().stream()
                .filter(entry -> !entry.getValue().isClosed())
                .map(nonnullValue -> Objects.requireNonNull(nonnullValue).getKey())
                .collect(Collectors.toUnmodifiableSet());
    }

    public int getConnectedPeerCount() {
        return getConnectedPeerIds().size();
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