package io.github.q7nm.sencentra.routing;

import io.github.q7nm.sencentra.protocol.JsonDecoding;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.network.transport.PeerConnection;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.routing.ProbePayload;
import io.github.q7nm.sencentra.protocol.RouteRequirements;
import io.github.q7nm.sencentra.protocol.payload.routing.ProbeAckPayload;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

public class RouteProbeService {

    private final String localNodeId;
    private final PeerManager peerManager;
    private final RoutingTable routingTable;
    private final ObjectMapper objectMapper;
    private final NetworkStatistics statistics;
    private final RelayPolicy relayPolicy;

    private final ConcurrentMap<String, PendingProbe> pendingProbes = new ConcurrentHashMap<>();

    public RouteProbeService(
            String localNodeId,
            PeerManager peerManager,
            RoutingTable routingTable,
            ObjectMapper objectMapper, NetworkStatistics statistics, RelayPolicy relayPolicy) {
        if (localNodeId == null || localNodeId.isBlank()) {
            throw new IllegalArgumentException("Local node ID must not be empty");
        }

        if (peerManager == null) {
            throw new IllegalArgumentException("Peer manager must not be null");
        }

        if (routingTable == null) {
            throw new IllegalArgumentException("Routing table must not be null");
        }

        if (objectMapper == null) {
            throw new IllegalArgumentException("Object mapper must not be null");
        }

        this.localNodeId = localNodeId;
        this.peerManager = peerManager;
        this.routingTable = routingTable;
        this.objectMapper = objectMapper;
        this.statistics = Objects.requireNonNull(statistics);
        this.relayPolicy = Objects.requireNonNull(relayPolicy);
    }

    public CompletableFuture<Boolean> probeRoute(String destinationId)
            throws IOException {

        if (destinationId == null || destinationId.isBlank()) {
            throw new IllegalArgumentException("Destination ID must not be empty");
        }

        Route route = routingTable.findRoute(destinationId)
                .orElseThrow(() -> new IllegalStateException("Route not found"));

        return probeRoute(route);
    }

    public CompletableFuture<Boolean> probeRoute(Route route) throws IOException {
        return probeRoute(route, RouteRequirements.TEXT);
    }

    public CompletableFuture<Boolean> probeRoute(Route route, RouteRequirements requirements)
            throws IOException {
        Objects.requireNonNull(route);
        Objects.requireNonNull(requirements);
        if (!requirements.permitsPath(route.path()) || !relayPolicy.permitsPath(route.path())) {
            return CompletableFuture.completedFuture(false);
        }
        if (route.isExpired() || !localNodeId.equals(route.path().getFirst())) {
            throw new IllegalArgumentException("Invalid or expired route");
        }

        String destinationId = route.destinationId();
        String probeId = UUID.randomUUID().toString();

        ProbePayload payload = new ProbePayload(
                probeId,
                System.currentTimeMillis(), requirements);

        CompletableFuture<Boolean> result = new CompletableFuture<>();
        PendingProbe pendingProbe = new PendingProbe(
                destinationId,
                route.path(), requirements,
                result);

        synchronized (pendingProbes) {
            if (pendingProbes.size() >= NetworkLimits.MAX_PENDING_PROBES) {
                throw new IOException("Too many pending route probes");
            }
            pendingProbes.put(probeId, pendingProbe);
        }

        long startedAt = System.nanoTime();
        CompletableFuture<Boolean> measured = result.whenComplete((success, error) -> {
            pendingProbes.remove(probeId, pendingProbe);
            if (!requirements.requiresFileRelay()) {
                statistics.recordProbe(pendingProbe.path(),
                        error == null && Boolean.TRUE.equals(success),
                        System.nanoTime() - startedAt);
                routingTable.notifyQualityChanged();
            }
        });
        result.orTimeout(5, TimeUnit.SECONDS);

        Packet packet = new Packet(
                PacketType.PROBE,
                localNodeId,
                destinationId,
                probeId,
                route.hopCount(),
                route.path(),
                1,
                objectMapper.valueToTree(payload));

        try {
            sendToPeer(route.nextHopId(), packet);
        } catch (IOException | RuntimeException exception) {
            result.completeExceptionally(exception);
        }

        return measured;
    }

    public void processProbe(
            Packet packet,
            String authenticatedPeerId) throws IOException {

        if (packet == null || packet.type() != PacketType.PROBE) {
            throw new IllegalArgumentException("Invalid PROBE packet");
        }

        if (authenticatedPeerId == null || authenticatedPeerId.isBlank()
                || !authenticatedPeerId.equals(packet.sourceId())) {
            throw new SecurityException("Unauthenticated PROBE sender");
        }

        ProbePayload payload = JsonDecoding.tree(objectMapper,
                packet.payload(),
                ProbePayload.class);

        if (!payload.probeId().equals(packet.requestId())) {
            throw new SecurityException("Probe ID mismatch");
        }

        List<String> path = packet.path();

        validatePath(path, packet.destinationId());

        int currentIndex = packet.hopIndex();

        if (currentIndex < 1 || currentIndex >= path.size()) {
            throw new IllegalArgumentException("Invalid PROBE hop index");
        }

        if (!localNodeId.equals(path.get(currentIndex))) {
            throw new SecurityException("PROBE reached an unexpected node");
        }

        if (!authenticatedPeerId.equals(path.get(currentIndex - 1))) {
            throw new SecurityException("PROBE arrived from an unexpected peer");
        }

        if (packet.ttl() != path.size() - currentIndex) {
            throw new IllegalArgumentException("Invalid PROBE TTL");
        }

        if (!payload.requirements().permitsPath(path) || !relayPolicy.permitsPath(path))
            return;
        if (currentIndex == path.size() - 1) {
            sendProbeAck(packet, payload);
            return;
        }

        if (!relayPolicy.allows(localNodeId, payload.requirements(), path.getFirst()))
            return;

        if (packet.ttl() <= 1) {
            throw new IllegalArgumentException("PROBE TTL expired");
        }

        String nextHopId = path.get(currentIndex + 1);

        Packet forwardedPacket = new Packet(
                PacketType.PROBE,
                localNodeId,
                packet.destinationId(),
                packet.requestId(),
                packet.ttl() - 1,
                path,
                currentIndex + 1,
                packet.payload());

        sendToPeer(nextHopId, forwardedPacket);
    }

    private void sendProbeAck(
            Packet originalPacket,
            ProbePayload probePayload) throws IOException {

        List<String> path = originalPacket.path();

        int previousIndex = path.size() - 2;
        String previousPeerId = path.get(previousIndex);

        ProbeAckPayload ackPayload = new ProbeAckPayload(
                probePayload.probeId(),
                System.currentTimeMillis(), probePayload.requirements());

        Packet ackPacket = new Packet(
                PacketType.PROBE_ACK,
                localNodeId,
                previousPeerId,
                originalPacket.requestId(),
                path.size() - 1,
                path,
                previousIndex,
                objectMapper.valueToTree(ackPayload));

        sendToPeer(previousPeerId, ackPacket);
    }

    public boolean processProbeAck(
            Packet packet,
            String authenticatedPeerId) throws IOException {

        if (packet == null || packet.type() != PacketType.PROBE_ACK) {
            throw new IllegalArgumentException("Invalid PROBE_ACK packet");
        }

        if (authenticatedPeerId == null || authenticatedPeerId.isBlank()
                || !authenticatedPeerId.equals(packet.sourceId())) {
            throw new SecurityException("Unauthenticated PROBE_ACK sender");
        }

        ProbeAckPayload payload = JsonDecoding.tree(objectMapper,
                packet.payload(),
                ProbeAckPayload.class);

        if (!payload.probeId().equals(packet.requestId())) {
            throw new SecurityException("Probe acknowledgment ID mismatch");
        }

        List<String> path = packet.path();

        if (path.size() < 2)
            throw new IllegalArgumentException("Invalid acknowledgment path");
        validatePath(path, path.getLast());

        int currentIndex = packet.hopIndex();

        if (currentIndex < 0 || currentIndex >= path.size() - 1) {
            throw new IllegalArgumentException("Invalid PROBE_ACK hop index");
        }

        if (!localNodeId.equals(path.get(currentIndex))) {
            throw new SecurityException("PROBE_ACK reached an unexpected node");
        }

        if (!authenticatedPeerId.equals(path.get(currentIndex + 1))) {
            throw new SecurityException("PROBE_ACK arrived from an unexpected peer");
        }

        if (!localNodeId.equals(packet.destinationId())) {
            throw new SecurityException("Invalid PROBE_ACK destination");
        }

        if (packet.ttl() != currentIndex + 1) {
            throw new IllegalArgumentException("Invalid PROBE_ACK TTL");
        }

        if (!payload.requirements().permitsPath(path) || !relayPolicy.permitsPath(path))
            return false;
        if (currentIndex > 0 && !relayPolicy.allows(localNodeId, payload.requirements(), path.getFirst()))
            return false;

        if (currentIndex == 0) {
            PendingProbe pending = pendingProbes.remove(packet.requestId());

            if (pending == null) {
                return false;
            }

            if (!pending.destinationId().equals(path.get(path.size() - 1))
                    || !pending.path().equals(path)
                    || !pending.requirements().equals(payload.requirements())) {
                pending.result().completeExceptionally(
                        new SecurityException("PROBE_ACK route mismatch"));
                return false;
            }

            pending.result().complete(true);
            return true;
        }

        String previousPeerId = path.get(currentIndex - 1);

        Packet forwardedPacket = new Packet(
                PacketType.PROBE_ACK,
                localNodeId,
                previousPeerId,
                packet.requestId(),
                packet.ttl() - 1,
                path,
                currentIndex - 1,
                packet.payload());

        sendToPeer(previousPeerId, forwardedPacket);

        return true;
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

    private void sendToPeer(
            String peerId,
            Packet packet) throws IOException {

        Optional<PeerConnection> connection = peerManager.getConnection(peerId);

        if (connection.isEmpty() || connection.get().isClosed()) {
            throw new IOException("Peer is not connected: " + peerId);
        }

        connection.get().send(packet);
    }

    private record PendingProbe(
            String destinationId,
            List<String> path,
            RouteRequirements requirements,
            CompletableFuture<Boolean> result) {
        private PendingProbe {
            path = List.copyOf(path);
        }
    }
}
