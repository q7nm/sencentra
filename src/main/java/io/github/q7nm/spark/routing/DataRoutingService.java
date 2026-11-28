package io.github.q7nm.spark.routing;

import io.github.q7nm.spark.network.transport.PeerConnection;
import io.github.q7nm.spark.network.metrics.NetworkStatistics;
import io.github.q7nm.spark.peer.PeerManager;
import io.github.q7nm.spark.protocol.Packet;
import io.github.q7nm.spark.protocol.PacketType;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

public class DataRoutingService {

    private final String localNodeId;
    private final PeerManager peerManager;
    private final RoutingTable routingTable;
    private final Consumer<Packet> deliveryHandler;
    private final NetworkStatistics statistics;
    private volatile RelayPolicy fileRelayPolicy = new RelayPolicy(0);

    public void setFileRelayPolicy(RelayPolicy policy) {
        fileRelayPolicy = java.util.Objects.requireNonNull(policy);
    }

    public DataRoutingService(
            String localNodeId,
            PeerManager peerManager,
            RoutingTable routingTable,
            Consumer<Packet> deliveryHandler, NetworkStatistics statistics) {

        if (localNodeId == null || localNodeId.isBlank()) {
            throw new IllegalArgumentException("Local node ID must not be empty");
        }

        if (peerManager == null) {
            throw new IllegalArgumentException("Peer manager must not be null");
        }

        if (routingTable == null) {
            throw new IllegalArgumentException("Routing table must not be null");
        }

        if (deliveryHandler == null) {
            throw new IllegalArgumentException("Delivery handler must not be null");
        }

        this.localNodeId = localNodeId;
        this.peerManager = peerManager;
        this.routingTable = routingTable;
        this.deliveryHandler = deliveryHandler;
        this.statistics = java.util.Objects.requireNonNull(statistics);
    }

    public void sendData(Packet packet) throws IOException {
        if (packet == null || packet.type() != PacketType.DATA) {
            throw new IllegalArgumentException("Invalid DATA packet");
        }

        sendRoutedPacket(packet);
    }

    public void processData(
            Packet packet,
            String authenticatedPeerId) throws IOException {

        if (packet == null || packet.type() != PacketType.DATA) {
            throw new IllegalArgumentException("Invalid DATA packet");
        }

        processRoutedPacket(packet, authenticatedPeerId);
    }

    public void sendRoutedPacket(Packet packet) throws IOException {
        validateRoutablePacket(packet);

        if (!localNodeId.equals(packet.sourceId())) {
            throw new SecurityException("Invalid packet source");
        }

        IOException failure = new IOException("No available route");
        for (Route route : routingTable.findRoutes(packet.destinationId())) {
            if (!peerManager.isConnected(route.nextHopId())) {
                routingTable.removeRoutesThrough(route.nextHopId());
                continue;
            }

            try {
                sendAlongPath(packet, route.path());
                return;
            } catch (IOException exception) {
                routingTable.removeRoute(route);
                failure = exception;
                if (packet.type() != PacketType.DATA) throw exception;
            }
        }
        throw failure;
    }

    public void sendAlongPath(
            Packet packet,
            List<String> path) throws IOException {

        validateRoutablePacket(packet);
        validatePath(path, packet.destinationId());

        if (!localNodeId.equals(packet.sourceId())) {
            throw new SecurityException("Invalid packet source");
        }

        if (!localNodeId.equals(path.get(0))) {
            throw new SecurityException("Route does not start with local node");
        }

        Packet routedPacket = new Packet(
                packet.type(),
                packet.sourceId(),
                packet.destinationId(),
                packet.requestId(),
                path.size() - 1,
                path,
                1,
                packet.payload());

        statistics.originatePacket(sendToPeer(path.get(1), routedPacket));
    }

    public void processRoutedPacket(
            Packet packet,
            String authenticatedPeerId) throws IOException {

        validateRoutablePacket(packet);

        if (authenticatedPeerId == null || authenticatedPeerId.isBlank()) {
            throw new SecurityException("Unauthenticated packet sender");
        }

        List<String> path = packet.path();

        validatePath(path, packet.destinationId());

        if (!packet.sourceId().equals(path.get(0))) {
            throw new SecurityException("Invalid packet source");
        }

        int currentIndex = packet.hopIndex();

        if (currentIndex < 1 || currentIndex >= path.size()) {
            throw new IllegalArgumentException("Invalid packet hop index");
        }

        if (!localNodeId.equals(path.get(currentIndex))) {
            throw new SecurityException("Packet reached an unexpected node");
        }

        if (!authenticatedPeerId.equals(path.get(currentIndex - 1))) {
            throw new SecurityException("Packet arrived from an unexpected peer");
        }

        int expectedTtl = path.size() - currentIndex;

        if (packet.ttl() != expectedTtl) {
            throw new IllegalArgumentException("Invalid packet TTL");
        }

        if (currentIndex == path.size() - 1) {
            deliveryHandler.accept(packet);
            statistics.deliverPacket();
            return;
        }

        if (packet.type() == PacketType.FILE_CHUNK || packet.type() == PacketType.FILE_FINISH) {
            var payload = packet.payload();
            if (payload == null || !payload.path("fileBytes").isIntegralNumber()
                    || !payload.path("fileBytes").canConvertToLong()) {
                throw new IllegalArgumentException("Invalid file relay size");
            }
            long bytes = payload.path("fileBytes").asLong();
            if (bytes < 0 || bytes > io.github.q7nm.spark.files.crypto.FileManifest.MAX_FILE_BYTES
                    || (packet.type() == PacketType.FILE_CHUNK && bytes == 0)
                    || !fileRelayPolicy.allows(localNodeId, new io.github.q7nm.spark.protocol.RouteRequirements(
                            Math.max(1, bytes), List.of()))) {
                statistics.forwardingFailed();
                return;
            }
        }

        String nextHopId = path.get(currentIndex + 1);

        Packet forwardedPacket = new Packet(
                packet.type(),
                packet.sourceId(),
                packet.destinationId(),
                packet.requestId(),
                packet.ttl() - 1,
                path,
                currentIndex + 1,
                packet.payload());

        try {
            statistics.relayPacket(sendToPeer(nextHopId, forwardedPacket));
        } catch (IOException | RuntimeException exception) {
            statistics.forwardingFailed();
            throw exception;
        }
    }

    private void validateRoutablePacket(Packet packet) {
        if (packet == null || !isRoutableType(packet.type())) {
            throw new IllegalArgumentException("Unsupported packet type");
        }

        if (packet.sourceId() == null || packet.sourceId().isBlank()) {
            throw new IllegalArgumentException("Packet source must not be empty");
        }

        if (packet.destinationId() == null || packet.destinationId().isBlank()) {
            throw new IllegalArgumentException("Packet destination must not be empty");
        }

        if ((isHandshakePacket(packet.type())
                || packet.type() == PacketType.DATA
                || packet.type() == PacketType.DELIVERY_ACK
                || packet.type() == PacketType.TYPING
                || packet.type() == PacketType.FILE_CHUNK || packet.type() == PacketType.FILE_FINISH
                || packet.type() == PacketType.FILE_ACK)
                && (packet.requestId() == null || packet.requestId().isBlank())) {
            throw new IllegalArgumentException("Packet request ID must not be empty");
        }
    }

    private boolean isRoutableType(PacketType type) {
        return type == PacketType.DATA
                || type == PacketType.DELIVERY_ACK
                || type == PacketType.TYPING
                || type == PacketType.FILE_CHUNK || type == PacketType.FILE_FINISH
                || type == PacketType.FILE_ACK
                || isHandshakePacket(type);
    }

    private boolean isHandshakePacket(PacketType type) {
        return type == PacketType.E2E_HELLO
                || type == PacketType.E2E_HELLO_REPLY
                || type == PacketType.E2E_AUTH
                || type == PacketType.E2E_READY;
    }

    private void validatePath(
            List<String> path,
            String destinationId) {

        if (path == null || path.size() < 2 || path.size() > 33) {
            throw new IllegalArgumentException("Invalid route path");
        }

        if (path.stream().anyMatch(id -> id == null || id.isBlank())) {
            throw new IllegalArgumentException("Route contains invalid node ID");
        }

        if (path.stream().distinct().count() != path.size()) {
            throw new IllegalArgumentException("Route contains a loop");
        }

        if (!destinationId.equals(path.get(path.size() - 1))) {
            throw new IllegalArgumentException("Invalid route destination");
        }
    }

    private int sendToPeer(
            String peerId,
            Packet packet) throws IOException {

        Optional<PeerConnection> connection = peerManager.getConnection(peerId);

        if (connection.isEmpty() || connection.get().isClosed()) {
            throw new IOException("Peer is not connected: " + peerId);
        }

        return connection.get().send(packet);
    }
}
