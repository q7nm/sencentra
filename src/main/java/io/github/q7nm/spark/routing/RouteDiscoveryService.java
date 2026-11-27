package io.github.q7nm.spark.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.peer.PeerManager;
import io.github.q7nm.spark.network.PeerConnection;
import io.github.q7nm.spark.protocol.Packet;
import io.github.q7nm.spark.protocol.PacketType;
import io.github.q7nm.spark.protocol.RouteRequestPayload;
import io.github.q7nm.spark.protocol.RouteReplyPayload;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

public class RouteDiscoveryService {

    private static final int MAX_TTL = 32;
    private static final long REQUEST_CACHE_LIFETIME = 60_000;
    private static final long ROUTE_LIFETIME = 60_000;

    private static final Pattern NODE_ID_PATTERN = Pattern.compile("[0-9a-f]{64}");

    private final String localNodeId;
    private final PeerManager peerManager;
    private final RoutingTable routingTable;
    private final ObjectMapper objectMapper;

    private final ConcurrentMap<String, SeenRequest> seenRequests = new ConcurrentHashMap<>();

    private final ConcurrentMap<String, String> pendingRequests = new ConcurrentHashMap<>();

    public RouteDiscoveryService(
            String localNodeId,
            PeerManager peerManager,
            RoutingTable routingTable,
            ObjectMapper objectMapper) {
        if (localNodeId == null
                || !NODE_ID_PATTERN.matcher(localNodeId).matches()) {
            throw new IllegalArgumentException("Invalid local node ID");
        }

        if (peerManager == null || routingTable == null || objectMapper == null) {
            throw new IllegalArgumentException("Dependencies must not be null");
        }

        this.localNodeId = localNodeId;
        this.peerManager = peerManager;
        this.routingTable = routingTable;
        this.objectMapper = objectMapper;
    }

    public String discoverRoute(String destinationId) throws IOException {

        if (destinationId == null
                || !NODE_ID_PATTERN.matcher(destinationId).matches()) {
            throw new IllegalArgumentException("Invalid destination ID");
        }

        if (destinationId.equals(localNodeId)) {
            throw new IllegalArgumentException("Cannot discover route to local node");
        }

        String requestId = UUID.randomUUID().toString();

        RouteRequestPayload payload = new RouteRequestPayload(
                requestId,
                localNodeId,
                destinationId,
                MAX_TTL,
                List.of(localNodeId));

        Packet packet = new Packet(
                PacketType.ROUTE_REQUEST,
                localNodeId,
                destinationId,
                requestId,
                MAX_TTL,
                payload.path(),
                0,
                objectMapper.valueToTree(payload));

        pendingRequests.put(requestId, destinationId);

        seenRequests.put(
                requestId,
                new SeenRequest(1, System.currentTimeMillis()
                        + REQUEST_CACHE_LIFETIME));

        int sentCount = sendToNeighbors(packet, null);

        if (sentCount == 0) {
            pendingRequests.remove(requestId);
            seenRequests.remove(requestId);
            throw new IOException("No connected peers available for route discovery");
        }

        return requestId;
    }

    public void processRouteRequest(
            Packet packet,
            String authenticatedPeerId) throws IOException {

        if (packet == null || packet.type() != PacketType.ROUTE_REQUEST) {
            throw new IllegalArgumentException("Invalid route request packet");
        }

        if (authenticatedPeerId == null
                || !authenticatedPeerId.equals(packet.sourceId())) {
            throw new SecurityException("Unauthenticated request sender");
        }

        RouteRequestPayload payload;

        try {
            payload = objectMapper.treeToValue(
                    packet.payload(),
                    RouteRequestPayload.class);
        } catch (Exception exception) {
            throw new IOException("Invalid route request payload", exception);
        }

        if (!packet.requestId().equals(payload.requestId())
                || !packet.destinationId().equals(payload.destinationId())
                || packet.ttl() != payload.ttl()
                || !packet.path().equals(payload.path())) {
            throw new SecurityException("Packet metadata mismatch");
        }

        if (!payload.path().get(payload.path().size() - 1)
                .equals(authenticatedPeerId)) {
            throw new SecurityException("Request path does not match sender");
        }

        if (payload.path().contains(localNodeId)) {
            return;
        }

        if (!markRequest(payload.requestId(), payload.path().size() + 1)) {
            return;
        }

        List<String> newPath = new ArrayList<>(payload.path());
        newPath.add(localNodeId);

        if (localNodeId.equals(payload.destinationId())) {
            sendRouteReply(payload, newPath, authenticatedPeerId);
            return;
        }

        if (payload.ttl() <= 1) {
            return;
        }

        RouteRequestPayload forwardedPayload = new RouteRequestPayload(
                payload.requestId(),
                payload.originId(),
                payload.destinationId(),
                payload.ttl() - 1,
                newPath);

        Packet forwardedPacket = new Packet(
                PacketType.ROUTE_REQUEST,
                localNodeId,
                payload.destinationId(),
                payload.requestId(),
                forwardedPayload.ttl(),
                forwardedPayload.path(),
                0,
                objectMapper.valueToTree(forwardedPayload));

        sendToNeighbors(forwardedPacket, authenticatedPeerId);
    }

    private void sendRouteReply(
            RouteRequestPayload request,
            List<String> path,
            String previousPeerId) throws IOException {

        RouteReplyPayload reply = new RouteReplyPayload(
                request.requestId(),
                request.originId(),
                request.destinationId(),
                path);

        int nextIndex = path.size() - 2;

        Packet replyPacket = new Packet(
                PacketType.ROUTE_REPLY,
                localNodeId,
                previousPeerId,
                request.requestId(),
                0,
                path,
                nextIndex,
                objectMapper.valueToTree(reply));

        PeerConnection connection = peerManager
                .getConnection(previousPeerId)
                .orElseThrow(() -> new IOException("Previous peer is disconnected"));

        connection.send(replyPacket);
    }

    public void processRouteReply(
            Packet packet,
            String authenticatedPeerId) throws IOException {

        if (packet == null || packet.type() != PacketType.ROUTE_REPLY) {
            throw new IllegalArgumentException("Invalid route reply packet");
        }

        if (authenticatedPeerId == null
                || !authenticatedPeerId.equals(packet.sourceId())) {
            throw new SecurityException("Unauthenticated reply sender");
        }

        RouteReplyPayload reply;

        try {
            reply = objectMapper.treeToValue(
                    packet.payload(),
                    RouteReplyPayload.class);
        } catch (Exception exception) {
            throw new IOException("Invalid route reply payload", exception);
        }

        List<String> path = reply.path();
        int hopIndex = packet.hopIndex();

        if (!packet.requestId().equals(reply.requestId())
                || !packet.path().equals(path)) {
            throw new SecurityException("Reply metadata mismatch");
        }

        if (hopIndex < 0 || hopIndex >= path.size() - 1) {
            throw new SecurityException("Invalid reply hop index");
        }

        if (!localNodeId.equals(path.get(hopIndex))) {
            throw new SecurityException("Reply reached an unexpected node");
        }

        if (!authenticatedPeerId.equals(path.get(hopIndex + 1))) {
            throw new SecurityException("Reply arrived from an unexpected peer");
        }

        if (!localNodeId.equals(packet.destinationId())) {
            throw new SecurityException("Reply is addressed to another node");
        }

        if (hopIndex == 0) {
            if (!localNodeId.equals(reply.originId())) {
                throw new SecurityException("Reply reached an invalid origin");
            }

            String expectedDestination = pendingRequests.get(reply.requestId());

            if (!reply.destinationId().equals(expectedDestination)) {
                throw new SecurityException("Unknown route discovery request");
            }

            Route route = new Route(
                    reply.destinationId(),
                    path.get(1),
                    path,
                    path.size() - 1,
                    System.currentTimeMillis(),
                    System.currentTimeMillis() + ROUTE_LIFETIME);

            routingTable.addRoute(route);
            pendingRequests.remove(reply.requestId());
            return;
        }

        int previousIndex = hopIndex - 1;
        String previousPeerId = path.get(previousIndex);

        Packet forwardedPacket = new Packet(
                PacketType.ROUTE_REPLY,
                localNodeId,
                previousPeerId,
                reply.requestId(),
                0,
                path,
                previousIndex,
                packet.payload());

        PeerConnection connection = peerManager
                .getConnection(previousPeerId)
                .orElseThrow(() -> new IOException("Previous peer is disconnected"));

        connection.send(forwardedPacket);
    }

    private boolean markRequest(String requestId, int pathLength) {

        long currentTime = System.currentTimeMillis();

        seenRequests.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= currentTime);

        AtomicBoolean accepted = new AtomicBoolean(false);

        seenRequests.compute(requestId, (id, existing) -> {

            if (existing == null
                    || existing.expiresAt() <= currentTime
                    || pathLength < existing.pathLength()) {

                accepted.set(true);

                return new SeenRequest(
                        pathLength,
                        currentTime + REQUEST_CACHE_LIFETIME);
            }

            return existing;
        });

        return accepted.get();
    }

    private int sendToNeighbors(Packet packet, String excludedPeerId)
            throws IOException {

        int sentCount = 0;

        for (String peerId : peerManager.getConnectedPeerIds()) {

            if (peerId.equals(excludedPeerId)) {
                continue;
            }

            PeerConnection connection = peerManager
                    .getConnection(peerId)
                    .orElse(null);

            if (connection == null || connection.isClosed()) {
                continue;
            }

            connection.send(packet);
            sentCount++;
        }

        return sentCount;
    }

    private record SeenRequest(
            int pathLength,
            long expiresAt) {
    }
}