package io.github.q7nm.spark.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.config.NetworkLimits;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

public class RouteDiscoveryService {

    private static final int MAX_TTL = 32;
    private static final long REQUEST_CACHE_LIFETIME = 60_000;
    private static final long ROUTE_LIFETIME = 60_000;
    private static final long DISCOVERY_TIMEOUT_SECONDS = 10;
    private static final long ROUTE_COLLECTION_QUIET_PERIOD_MILLIS = 500;
    private static final long ROUTE_COLLECTION_MAX_MILLIS = 2_000;

    private static final ScheduledExecutorService COMPLETION_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "spark-route-discovery");
                thread.setDaemon(true);
                return thread;
            });

    private static final Pattern NODE_ID_PATTERN = Pattern.compile("[0-9a-f]{64}");

    private final String localNodeId;
    private final PeerManager peerManager;
    private final RoutingTable routingTable;
    private final ObjectMapper objectMapper;

    private final ConcurrentMap<String, SeenRequest> seenRequests = new ConcurrentHashMap<>();

    private final ConcurrentMap<String, PendingRequest> pendingRequests = new ConcurrentHashMap<>();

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
        return startDiscovery(destinationId).requestId();
    }

    public java.util.Optional<Route> findDirectRoute(String destinationId) {
        if (destinationId == null
                || !NODE_ID_PATTERN.matcher(destinationId).matches()
                || destinationId.equals(localNodeId)
                || !peerManager.isConnected(destinationId)) {
            return java.util.Optional.empty();
        }

        long now = System.currentTimeMillis();
        Route directRoute = new Route(
                destinationId,
                destinationId,
                List.of(localNodeId, destinationId),
                1,
                now,
                now + ROUTE_LIFETIME);

        routingTable.addRoute(directRoute);
        return routingTable.findRoute(destinationId);
    }

    public CompletableFuture<Route> discoverRouteAsync(String destinationId) {
        try {
            return startDiscovery(destinationId).future();
        } catch (IOException | RuntimeException exception) {
            return CompletableFuture.failedFuture(exception);
        }
    }

    private DiscoveryAttempt startDiscovery(String destinationId) throws IOException {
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

        CompletableFuture<Route> future = new CompletableFuture<>();
        PendingRequest pending = new PendingRequest(destinationId, future);
        synchronized (pendingRequests) {
            if (pendingRequests.size() >= NetworkLimits.MAX_PENDING_DISCOVERIES) {
                throw new IOException("Too many pending route discoveries");
            }
            pendingRequests.put(requestId, pending);
        }

        future.orTimeout(DISCOVERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        future.whenComplete((route, error) -> {
            pendingRequests.remove(requestId, pending);
            pending.cancelCompletionTask();
        });

        if (!markRequest(requestId, 1)) {
            future.completeExceptionally(new IOException("Route request cache is full"));
            throw new IOException("Route request cache is full");
        }

        try {
            int sentCount = sendToNeighbors(packet, null);

            if (sentCount == 0) {
                throw new IOException("No connected peers available for route discovery");
            }
        } catch (IOException | RuntimeException exception) {
            pendingRequests.remove(requestId, pending);
            future.completeExceptionally(exception);
            throw exception;
        }

        return new DiscoveryAttempt(requestId, future);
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

        if (!packet.requestId().equals(reply.requestId())
                || !packet.path().equals(path)) {
            throw new SecurityException("Reply metadata mismatch");
        }

        if (path == null || path.size() < 2 || path.size() > MAX_TTL + 1
                || path.stream().anyMatch(id -> id == null || id.isBlank())
                || path.stream().distinct().count() != path.size()
                || !path.get(0).equals(reply.originId())
                || !path.get(path.size() - 1).equals(reply.destinationId())) {
            throw new SecurityException("Invalid route reply path");
        }

        int hopIndex = packet.hopIndex();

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

            PendingRequest pending = pendingRequests.get(reply.requestId());

            if (pending == null) {
                return;
            }

            if (!reply.destinationId().equals(pending.destinationId())) {
                throw new SecurityException("Route reply destination mismatch");
            }

            long now = System.currentTimeMillis();
            Route route = new Route(
                    reply.destinationId(),
                    path.get(1),
                    path,
                    path.size() - 1,
                    now,
                    now + ROUTE_LIFETIME);

            routingTable.addRoute(route);
            Route selectedRoute = routingTable.findRoute(reply.destinationId()).orElse(route);

            pending.consider(selectedRoute, () ->
                    completeDiscovery(reply.requestId(), pending));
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

    private void completeDiscovery(
            String requestId,
            PendingRequest pending) {

        if (!pendingRequests.remove(requestId, pending)) {
            return;
        }

        Route bestRoute = routingTable.findRoute(pending.destinationId())
                .orElse(pending.bestRoute());

        if (bestRoute == null) {
            pending.future().completeExceptionally(
                    new IOException("Route discovery completed without a route"));
            return;
        }

        pending.future().complete(bestRoute);
    }

    private synchronized boolean markRequest(String requestId, int pathLength) {

        long currentTime = System.currentTimeMillis();

        SeenRequest previous = seenRequests.get(requestId);
        if (previous != null && previous.expiresAt() > currentTime
                && pathLength >= previous.pathLength()) {
            return false;
        }

        if (previous == null && seenRequests.size() >= NetworkLimits.MAX_SEEN_REQUESTS) {
            seenRequests.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= currentTime);
            if (seenRequests.size() >= NetworkLimits.MAX_SEEN_REQUESTS) return false;
        }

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

    public synchronized void removeExpiredRequests() {
        long now = System.currentTimeMillis();
        seenRequests.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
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

            try {
                connection.send(packet);
                sentCount++;
            } catch (IOException exception) {
                connection.close();
            }
        }

        return sentCount;
    }

    private record DiscoveryAttempt(
            String requestId,
            CompletableFuture<Route> future) {
    }

    private static final class PendingRequest {

        private final String destinationId;
        private final CompletableFuture<Route> future;
        private final long startedAt = System.currentTimeMillis();

        private Route bestRoute;
        private ScheduledFuture<?> completionTask;

        private PendingRequest(
                String destinationId,
                CompletableFuture<Route> future) {
            this.destinationId = destinationId;
            this.future = future;
        }

        private synchronized void consider(Route route, Runnable completion) {
            if (route == null) {
                return;
            }

            if (bestRoute != null && route.hopCount() >= bestRoute.hopCount()) {
                return;
            }

            bestRoute = route;

            if (completionTask != null) {
                completionTask.cancel(false);
            }

            long elapsed = System.currentTimeMillis() - startedAt;
            long remaining = Math.max(0, ROUTE_COLLECTION_MAX_MILLIS - elapsed);
            long delay = Math.min(ROUTE_COLLECTION_QUIET_PERIOD_MILLIS, remaining);

            completionTask = COMPLETION_SCHEDULER.schedule(
                    completion,
                    delay,
                    TimeUnit.MILLISECONDS);
        }

        private synchronized Route bestRoute() {
            return bestRoute;
        }

        private synchronized void cancelCompletionTask() {
            if (completionTask != null) {
                completionTask.cancel(false);
                completionTask = null;
            }
        }

        private String destinationId() {
            return destinationId;
        }

        private CompletableFuture<Route> future() {
            return future;
        }
    }

    private record SeenRequest(
            int pathLength,
            long expiresAt) {
    }
}