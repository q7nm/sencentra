package io.github.q7nm.sencentra.routing;

import io.github.q7nm.sencentra.protocol.JsonDecoding;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.network.transport.PeerConnection;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.routing.RouteRequestPayload;
import io.github.q7nm.sencentra.protocol.payload.routing.RouteReplyPayload;
import io.github.q7nm.sencentra.protocol.RouteRequirements;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Pattern;

public class RouteDiscoveryService {

    private static final int MAX_TTL = 32;
    private static final long REQUEST_CACHE_LIFETIME = 60_000;
    private static final long ROUTE_LIFETIME = 60_000;
    private static final long DISCOVERY_TIMEOUT_SECONDS = 10;
    private static final long ROUTE_COLLECTION_MILLIS = 1500;

    private static final ScheduledExecutorService COMPLETION_SCHEDULER = Executors
            .newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "sencentra-route-discovery");
                thread.setDaemon(true);
                return thread;
            });

    private static final Pattern NODE_ID_PATTERN = Pattern.compile("[0-9a-f]{64}");

    private final String localNodeId;
    private final PeerManager peerManager;
    private final RoutingTable routingTable;
    private final ObjectMapper objectMapper;
    private final RelayPolicy relayPolicy;

    private final ConcurrentMap<RequestKey, SeenRequest> seenRequests = new ConcurrentHashMap<>();

    private final ConcurrentMap<String, PendingRequest> pendingRequests = new ConcurrentHashMap<>();

    public RouteDiscoveryService(
            String localNodeId,
            PeerManager peerManager,
            RoutingTable routingTable,
            ObjectMapper objectMapper, RelayPolicy relayPolicy) {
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
        this.relayPolicy = Objects.requireNonNull(relayPolicy);
    }

    public String discoverRoute(String destinationId) throws IOException {
        return startDiscovery(destinationId, RouteRequirements.TEXT).requestId();
    }

    public Set<String> connectedPeerIds() {
        return Set.copyOf(peerManager.getConnectedPeerIds());
    }

    public Optional<Route> findDirectRoute(String destinationId) {
        if (destinationId == null
                || !NODE_ID_PATTERN.matcher(destinationId).matches()
                || destinationId.equals(localNodeId)
                || !peerManager.isConnected(destinationId)) {
            return Optional.empty();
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
        return routingTable.findRoutes(destinationId).stream()
                .filter(route -> route.hopCount() == 1).findFirst();
    }

    public CompletableFuture<Route> discoverRouteAsync(String destinationId) {
        return discoverCandidatesAsync(destinationId, RouteRequirements.TEXT)
                .thenApply(candidates -> routingTable.findRoute(destinationId)
                        .orElseGet(candidates::getFirst));
    }

    public CompletableFuture<List<Route>> discoverCandidatesAsync(
            String destinationId, RouteRequirements requirements) {
        try {
            return startDiscovery(destinationId, requirements).future();
        } catch (IOException | RuntimeException exception) {
            return CompletableFuture.failedFuture(exception);
        }
    }

    private DiscoveryAttempt startDiscovery(String destinationId, RouteRequirements requirements)
            throws IOException {
        Objects.requireNonNull(requirements);
        requirements = relayPolicy.withAvoided(requirements, localNodeId, destinationId);
        if (requirements.excludedNodes().contains(localNodeId)
                || requirements.excludedNodes().contains(destinationId)) {
            throw new IllegalArgumentException("Route endpoint is excluded");
        }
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
                List.of(localNodeId), requirements);

        Packet packet = new Packet(
                PacketType.ROUTE_REQUEST,
                localNodeId,
                destinationId,
                requestId,
                MAX_TTL,
                payload.path(),
                0,
                objectMapper.valueToTree(payload));

        CompletableFuture<List<Route>> future = new CompletableFuture<>();
        PendingRequest pending = new PendingRequest(destinationId, requirements, future);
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

        if (!markRequest(localNodeId, requestId, payload.path())) {
            future.completeExceptionally(new IOException("Route request cache is full"));
            throw new IOException("Route request cache is full");
        }

        try {
            int sentCount = sendToNeighbors(packet, null, requirements);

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
            payload = JsonDecoding.tree(objectMapper,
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

        if (payload.path().size() + payload.ttl() > MAX_TTL + 1) {
            throw new SecurityException("Invalid request hop budget");
        }

        if (!payload.requirements().permitsPath(payload.path()))
            return;
        if (!localNodeId.equals(payload.destinationId())
                && !relayPolicy.allows(localNodeId, payload.requirements(), payload.originId()))
            return;
        if (payload.path().stream().skip(1).anyMatch(relayPolicy::avoids))
            return;

        if (!markRequest(payload.originId(), payload.requestId(), payload.path())) {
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
                newPath, payload.requirements());

        Packet forwardedPacket = new Packet(
                PacketType.ROUTE_REQUEST,
                localNodeId,
                payload.destinationId(),
                payload.requestId(),
                forwardedPayload.ttl(),
                forwardedPayload.path(),
                0,
                objectMapper.valueToTree(forwardedPayload));

        sendToNeighbors(forwardedPacket, authenticatedPeerId, payload.requirements());
    }

    private void sendRouteReply(
            RouteRequestPayload request,
            List<String> path,
            String previousPeerId) throws IOException {

        RouteReplyPayload reply = new RouteReplyPayload(
                request.requestId(),
                request.originId(),
                request.destinationId(),
                path, request.requirements());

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
            reply = JsonDecoding.tree(objectMapper,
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

        if (!reply.requirements().permitsPath(path))
            return;
        if (!relayPolicy.permitsPath(path))
            return;
        if (hopIndex > 0 && !relayPolicy.allows(localNodeId, reply.requirements(), reply.originId()))
            return;

        if (hopIndex == 0) {
            if (!localNodeId.equals(reply.originId())) {
                throw new SecurityException("Reply reached an invalid origin");
            }

            PendingRequest pending = pendingRequests.get(reply.requestId());

            if (pending == null) {
                return;
            }

            if (!reply.destinationId().equals(pending.destinationId())
                    || !reply.requirements().equals(pending.requirements())) {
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

            pending.consider(route, () -> {
                if (!pending.requirements().requiresFileRelay())
                    routingTable.addRoute(route);
            },
                    () -> completeDiscovery(reply.requestId(), pending));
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

        List<Route> candidates = routingTable.rank(pending.candidates().stream()
                .filter(route -> !route.isExpired() && relayPolicy.permitsPath(route.path())
                        && peerManager.isConnected(route.nextHopId()))
                .toList());

        if (candidates.isEmpty()) {
            pending.future().completeExceptionally(
                    new IOException("Route discovery completed without a route"));
            return;
        }

        pending.future().complete(candidates);
    }

    private synchronized boolean markRequest(String originId, String requestId, List<String> path) {
        long now = System.currentTimeMillis();
        RequestKey key = new RequestKey(originId, requestId);
        SeenRequest seen = seenRequests.get(key);
        if (seen == null || seen.expiresAt() <= now) {
            if (seen == null && seenRequests.size() >= NetworkLimits.MAX_SEEN_REQUESTS) {
                removeExpiredRequests();
                if (seenRequests.size() >= NetworkLimits.MAX_SEEN_REQUESTS)
                    return false;
            }
            seen = new SeenRequest(new HashSet<>(), now + REQUEST_CACHE_LIFETIME);
            seenRequests.put(key, seen);
        }

        if (seen.paths().size() >= NetworkLimits.MAX_DISCOVERY_PATHS_PER_REQUEST)
            return false;
        String firstHop = path.size() > 1 ? path.get(1) : localNodeId;
        long sameFirstHop = seen.paths().stream()
                .filter(existing -> (existing.size() > 1 ? existing.get(1) : localNodeId)
                        .equals(firstHop))
                .count();
        if (sameFirstHop >= 2)
            return false;
        return seen.paths().add(List.copyOf(path));
    }

    public synchronized void removeExpiredRequests() {
        long now = System.currentTimeMillis();
        seenRequests.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
    }

    private int sendToNeighbors(Packet packet, String excludedPeerId, RouteRequirements requirements)
            throws IOException {

        int sentCount = 0;

        for (String peerId : peerManager.getConnectedPeerIds()) {

            if (peerId.equals(excludedPeerId) || packet.path().contains(peerId)
                    || requirements.excludedNodes().contains(peerId)
                    || !peerId.equals(packet.destinationId()) && relayPolicy.avoids(peerId)) {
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
            CompletableFuture<List<Route>> future) {
    }

    private static final class PendingRequest {

        private final String destinationId;
        private final RouteRequirements requirements;
        private final CompletableFuture<List<Route>> future;
        private final long startedAt = System.currentTimeMillis();

        private final Map<List<String>, Route> paths = new HashMap<>();
        private ScheduledFuture<?> completionTask;

        private PendingRequest(
                String destinationId, RouteRequirements requirements,
                CompletableFuture<List<Route>> future) {
            this.destinationId = destinationId;
            this.requirements = requirements;
            this.future = future;
        }

        private synchronized void consider(Route route, Runnable store, Runnable completion) {
            if (future.isDone() || paths.size() >= NetworkLimits.MAX_DISCOVERY_PATHS_PER_REQUEST
                    || paths.putIfAbsent(route.path(), route) != null)
                return;
            store.run();
            if (completionTask != null)
                return;

            long elapsed = System.currentTimeMillis() - startedAt;
            long delay = Math.min(ROUTE_COLLECTION_MILLIS, Math.max(0, 9500 - elapsed));
            completionTask = COMPLETION_SCHEDULER.schedule(completion, delay, TimeUnit.MILLISECONDS);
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

        private synchronized List<Route> candidates() {
            return List.copyOf(paths.values());
        }

        private RouteRequirements requirements() {
            return requirements;
        }

        private CompletableFuture<List<Route>> future() {
            return future;
        }
    }

    private record RequestKey(String originId, String requestId) {
    }

    private record SeenRequest(
            Set<List<String>> paths,
            long expiresAt) {
    }
}