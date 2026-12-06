package io.github.q7nm.sencentra.protocol;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.metrics.TokenBucket;
import io.github.q7nm.sencentra.network.relay.StorageCapacityService;
import io.github.q7nm.sencentra.network.transport.PeerConnection;
import io.github.q7nm.sencentra.peer.PeerExchangeService;
import io.github.q7nm.sencentra.peer.PeerExchangeService.PeerListSnapshot;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.payload.ProfilePayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.AuthPayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.HelloPayload;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.routing.RouteDiscoveryService;
import io.github.q7nm.sencentra.routing.RouteProbeService;
import io.github.q7nm.sencentra.routing.RoutingTable;
import io.github.q7nm.sencentra.security.session.AuthService;
import io.github.q7nm.sencentra.security.session.HelloService;
import io.github.q7nm.sencentra.security.session.HelloSession;
import io.github.q7nm.sencentra.security.session.VerifiedHello;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;

public class PacketDispatcher {

    private final NodeIdentity identity;
    private final HelloService helloService;
    private final AuthService authService;
    private final PeerManager peerManager;
    private final RoutingTable routingTable;
    private final PeerStorage peerStorage;
    private final PeerExchangeService peerExchangeService;
    private final RouteDiscoveryService routeDiscoveryService;
    private final RouteProbeService routeProbeService;
    private final ObjectMapper objectMapper;
    private final DataRoutingService dataRoutingService;
    private final NetworkStatistics statistics;
    private final StorageCapacityService storageCapacity;
    private final TokenBucket globalRoutes = new TokenBucket(512, 256);
    private final TokenBucket globalHandshakes = new TokenBucket(128, 64);
    private final TokenBucket globalSessionMissing = new TokenBucket(64, 16);
    private final TokenBucket globalAnnouncements = new TokenBucket(512, 256);
    private final ProfileTrafficBudget globalProfiles = ProfileTrafficBudget.global();
    private final AtomicBoolean gossipDirty = new AtomicBoolean();
    private long lastGossip = System.nanoTime();

    private volatile Consumer<Packet> localDeliveryHandler = packet -> {
        throw new IllegalStateException("Local delivery handler is not set");
    };

    public PacketDispatcher(
            NodeIdentity identity,
            HelloService helloService,
            AuthService authService,
            PeerManager peerManager,
            RoutingTable routingTable,
            PeerStorage peerStorage,
            PeerExchangeService peerExchangeService,
            RouteDiscoveryService routeDiscoveryService,
            RouteProbeService routeProbeService,
            ObjectMapper objectMapper, NetworkStatistics statistics, StorageCapacityService storageCapacity) {
        if (identity == null || helloService == null || authService == null
                || peerManager == null || routingTable == null
                || peerStorage == null || peerExchangeService == null
                || routeDiscoveryService == null || routeProbeService == null
                || objectMapper == null) {
            throw new IllegalArgumentException("Dependencies must not be null");
        }

        this.identity = identity;
        this.helloService = helloService;
        this.authService = authService;
        this.peerManager = peerManager;
        this.routingTable = routingTable;
        this.peerStorage = peerStorage;
        this.peerExchangeService = peerExchangeService;
        this.routeDiscoveryService = routeDiscoveryService;
        this.routeProbeService = routeProbeService;
        this.objectMapper = objectMapper;
        this.statistics = Objects.requireNonNull(statistics);
        this.storageCapacity = Objects.requireNonNull(storageCapacity);

        this.dataRoutingService = new DataRoutingService(
                identity.nodeId(),
                peerManager,
                routingTable,
                this::deliverLocal, statistics);
        this.dataRoutingService.setFileRefusalIdentity(identity);
    }

    public DataRoutingService getDataRoutingService() {
        return dataRoutingService;
    }

    public void setLocalDeliveryHandler(Consumer<Packet> handler) {
        if (handler == null) {
            throw new IllegalArgumentException("Handler must not be null");
        }

        this.localDeliveryHandler = handler;
    }

    private volatile Runnable peerChangeHandler = () -> {
    };
    private volatile java.util.function.Consumer<String> peerDisconnectedHandler = peerId -> {
    };

    public void setPeerChangeHandler(Runnable handler) {
        this.peerChangeHandler = Objects.requireNonNull(handler);
    }

    public void attach(PeerConnection connection) {
        attach(connection, null);
    }

    public void attach(PeerConnection connection, String expectedNodeId) {
        attach(connection, expectedNodeId, () -> true, peerId -> {
        });
    }

    public void attach(PeerConnection connection, String expectedNodeId,
            BooleanSupplier allowed, Consumer<String> authenticatedHandler) {
        if (connection == null) {
            throw new IllegalArgumentException("Connection must not be null");
        }

        try {
            HelloSession localHello = helloService.createHello(identity);
            Session session = new Session(connection, localHello, expectedNodeId,
                    allowed, authenticatedHandler);

            connection.setPacketHandler(packet -> handle(session, packet));

            connection.send(createPacket(
                    PacketType.HELLO,
                    null,
                    objectMapper.valueToTree(localHello.payload())));

        } catch (GeneralSecurityException | IOException e) {
            connection.close();
            throw new IllegalStateException("Cannot start handshake", e);
        }
    }

    private void deliverLocal(Packet packet) {
        localDeliveryHandler.accept(packet);
    }

    private void handle(Session session, Packet packet) {
        try {
            if (session.peerId == null) {
                handleUnauthenticated(session, packet);
            } else {
                if (!admitAuthenticated(session, packet))
                    return;
                handleAuthenticated(session, packet);
            }
        } catch (Exception e) {
            report(session, packet, e);

            boolean fatal = session.peerId == null
                    || e instanceof SecurityException
                    || e instanceof GeneralSecurityException;

            if (fatal) {
                session.connection.close();
            }
        }
    }

    private boolean admitAuthenticated(Session session, Packet packet) {
        PacketType type = packet.type();
        if (ProfilePayload.handles(type)) {
            int bytes;
            try {
                bytes = ProfilePayload.frameBudgetBytes(type, packet.payload());
            } catch (IllegalArgumentException exception) {
                statistics.rejectControlPacket();
                return false;
            }
            if (!session.profiles.admit(bytes)) {
                rejectLocalControl(session);
                return false;
            }
            if (!globalProfiles.admit(bytes)) {
                statistics.rejectControlPacket();
                return false;
            }
        }
        TokenBucket local;
        TokenBucket global;
        switch (type) {
            case FILE_REJECT, ROUTE_REQUEST, ROUTE_REPLY, PROBE, PROBE_ACK, STORAGE_QUERY, STORAGE_CAPACITY,
                    STORAGE_UPLOAD, STORAGE_UPLOAD_RESULT,
                    STORAGE_DOWNLOAD, STORAGE_DOWNLOAD_RESULT, STORAGE_RECEIPT, STORAGE_RECEIPT_RESULT -> {
                local = session.routes;
                global = globalRoutes;
            }
            case E2E_HELLO, E2E_HELLO_REPLY, E2E_AUTH, E2E_READY, TYPING, PROFILE_QUERY, PROFILE_RESULT -> {
                local = session.handshakes;
                global = globalHandshakes;
            }
            case SESSION_MISSING -> {
                local = session.sessionMissing;
                global = globalSessionMissing;
            }
            case PEER_LIST, PEER_ANNOUNCE -> {
                local = session.announcements;
                global = globalAnnouncements;
            }
            default -> {
                return true;
            }
        }

        if (!local.tryConsume(1)) {
            rejectLocalControl(session);
            return false;
        }
        if (!global.tryConsume(1)) {
            statistics.rejectControlPacket();
            return false;
        }
        return true;
    }

    private void rejectLocalControl(Session session) {
        statistics.rejectControlPacket();
        long now = System.nanoTime();
        if (now - session.violationWindow >= TimeUnit.SECONDS.toNanos(10)) {
            session.violationWindow = now;
            session.violations = 0;
        }
        if (++session.violations >= 32)
            session.connection.close();
    }

    private void handleUnauthenticated(Session session, Packet packet)
            throws Exception {

        switch (packet.type()) {
            case HELLO -> processHello(session, packet);
            case AUTH -> processAuth(session, packet);
            default -> throw new SecurityException(
                    "Packet before authentication: " + packet.type());
        }
    }

    private void processHello(Session session, Packet packet)
            throws Exception {

        if (session.remoteHello != null) {
            throw new SecurityException("Duplicate HELLO");
        }

        HelloPayload payload = JsonDecoding.tree(objectMapper,
                packet.payload(),
                HelloPayload.class);

        if (!payload.nodeId().equals(packet.sourceId())) {
            throw new SecurityException("HELLO source mismatch");
        }

        VerifiedHello remoteHello = helloService.verifyHello(payload);

        if (session.expectedNodeId != null
                && !session.expectedNodeId.equals(payload.nodeId())) {
            throw new SecurityException("Connected node does not match expected Node ID"
                    + " (endpoint=" + session.connection.remoteAddress()
                    + ", expected=" + session.expectedNodeId
                    + ", received=" + payload.nodeId() + ")");
        }

        if (identity.nodeId().equals(payload.nodeId())) {
            throw new SecurityException("Connection to self");
        }

        session.remoteHello = remoteHello;

        AuthPayload auth = authService.createAuth(
                identity,
                session.localHello.payload(),
                remoteHello);

        session.connection.send(createPacket(
                PacketType.AUTH,
                payload.nodeId(),
                objectMapper.valueToTree(auth)));
    }

    private void processAuth(Session session, Packet packet)
            throws Exception {

        if (session.remoteHello == null) {
            throw new SecurityException("AUTH before HELLO");
        }

        AuthPayload auth = JsonDecoding.tree(objectMapper,
                packet.payload(),
                AuthPayload.class);

        authService.verifyAuth(
                auth,
                session.remoteHello,
                session.localHello.payload());

        String peerId = session.remoteHello.payload().nodeId();
        if (!peerId.equals(packet.sourceId()) || !identity.nodeId().equals(packet.destinationId())) {
            throw new SecurityException("AUTH identity mismatch");
        }

        if (!session.allowed.getAsBoolean()) {
            session.connection.close();
            return;
        }

        long now = System.currentTimeMillis();

        peerStorage.rememberAuthenticatedPeer(peerId,
                session.remoteHello.payload().publicKey());
        peerStorage.updateLastSeen(peerId, now);

        session.connection.setCloseHandler(closed -> {
            peerManager.unregisterConnection(peerId, closed);
            if (!peerManager.isConnected(peerId)) {
                routingTable.removeRoutesThrough(peerId);
                peerDisconnectedHandler.accept(peerId);
            }
            peerChangeHandler.run();
        });

        peerManager.registerAuthenticatedPeer(peerId, session.connection);
        session.peerId = peerId;

        if (!session.allowed.getAsBoolean()) {
            session.connection.close();
            return;
        }

        session.connection.markAuthenticated();
        session.connection.setReadTimeoutMillis(45_000);
        session.authenticatedHandler.accept(peerId);
        peerChangeHandler.run();
        sendPeerLists(session.connection, peerId);
        gossipDirty.set(true);
    }

    public void setPeerDisconnectedHandler(Consumer<String> handler) {
        this.peerDisconnectedHandler = Objects.requireNonNull(handler);
    }

    private void handleAuthenticated(Session session, Packet packet)
            throws Exception {

        String peerId = session.peerId;

        switch (packet.type()) {
            case PEER_ANNOUNCE -> {
                if (peerExchangeService.processAnnouncementPacket(packet, peerId)) {
                    peerChangeHandler.run();
                    gossipDirty.set(true);
                }
            }
            case PEER_LIST -> {
                if (!peerExchangeService.processPeerListPacket(packet, peerId).isEmpty()) {
                    peerChangeHandler.run();
                    gossipDirty.set(true);
                }
            }
            case ROUTE_REQUEST -> routeDiscoveryService.processRouteRequest(packet, peerId);
            case ROUTE_REPLY -> routeDiscoveryService.processRouteReply(packet, peerId);
            case PROBE -> routeProbeService.processProbe(packet, peerId);
            case PROBE_ACK -> routeProbeService.processProbeAck(packet, peerId);
            case STORAGE_QUERY, STORAGE_CAPACITY, STORAGE_UPLOAD, STORAGE_UPLOAD_RESULT,
                    STORAGE_DOWNLOAD, STORAGE_DOWNLOAD_RESULT, STORAGE_RECEIPT, STORAGE_RECEIPT_RESULT ->
                storageCapacity.handle(packet, peerId,
                        session.connection, session.remoteHello.identityPublicKey());
            case DATA, DELIVERY_ACK, SESSION_MISSING, E2E_HELLO, E2E_HELLO_REPLY, E2E_AUTH, E2E_READY, TYPING,
                    PROFILE_QUERY,
                    PROFILE_RESULT, FILE_CHUNK, FILE_FINISH, FILE_ACK, FILE_REJECT ->
                dataRoutingService.processRoutedPacket(packet, peerId);
            case PING -> {
                validateHeartbeat(packet, peerId);
                session.connection.send(createPacket(PacketType.PONG, peerId, null));
            }
            case PONG -> validateHeartbeat(packet, peerId);
            case HELLO, AUTH -> throw new SecurityException("Repeated handshake packet");
            default -> throw new IllegalArgumentException(
                    "Packet type is not supported yet: " + packet.type());
        }
    }

    private void validateHeartbeat(Packet packet, String peerId) {
        if (!peerId.equals(packet.sourceId())
                || !identity.nodeId().equals(packet.destinationId())) {
            throw new SecurityException("Invalid heartbeat");
        }
    }

    public void pingPeers() {
        for (String peerId : peerManager.getConnectedPeerIds()) {
            PeerConnection connection = peerManager.getConnection(peerId).orElse(null);
            if (connection == null)
                continue;
            try {
                connection.send(createPacket(PacketType.PING, peerId, null));
            } catch (IOException | RuntimeException exception) {
                connection.close();
            }
        }
    }

    public void announceToPeers() throws Exception {
        gossipDirty.set(true);
    }

    public void flushPeerUpdates() {
        long now = System.nanoTime();
        if (!gossipDirty.getAndSet(false)
                && now - lastGossip < TimeUnit.MINUTES.toNanos(5))
            return;

        try {
            broadcastPeerList(null);
            lastGossip = System.nanoTime();
        } catch (Exception exception) {
            gossipDirty.set(true);
            System.err.println("[sencentra] Peer list refresh failed: " + exception.getClass().getSimpleName());
        }
    }

    private void broadcastPeerList(String excludedPeerId) throws Exception {
        PeerListSnapshot snapshot = null;
        for (String peerId : peerManager.getConnectedPeerIds()) {
            if (peerId.equals(excludedPeerId)) {
                continue;
            }

            PeerConnection connection = peerManager.getConnection(peerId).orElse(null);

            if (connection == null || connection.isClosed()) {
                continue;
            }

            if (snapshot == null)
                snapshot = peerExchangeService.createPeerListSnapshot();

            try {
                for (Packet packet : snapshot.packetsFor(peerId)) {
                    connection.send(packet);
                }
            } catch (IOException exception) {
                connection.close();
            }
        }
    }

    private void sendPeerLists(PeerConnection connection, String peerId) throws Exception {
        for (Packet packet : peerExchangeService.createPeerListPackets(peerId)) {
            connection.send(packet);
        }
    }

    private Packet createPacket(
            PacketType type,
            String destinationId,
            JsonNode payload) {

        return new Packet(
                type,
                identity.nodeId(),
                destinationId,
                null,
                0,
                List.of(),
                0,
                payload);
    }

    private void report(Session session, Packet packet, Exception e) {
        String peer = session.peerId == null ? "unauthenticated" : session.peerId;

        System.err.println("[sencentra] " + packet.type() + " from " + peer
                + " failed: " + e);
    }

    private static final class Session {

        private final PeerConnection connection;
        private final HelloSession localHello;
        private final String expectedNodeId;
        private final BooleanSupplier allowed;
        private final Consumer<String> authenticatedHandler;
        private volatile VerifiedHello remoteHello;
        private volatile String peerId;
        private final TokenBucket routes = new TokenBucket(
                NetworkLimits.ROUTE_PACKET_BURST, NetworkLimits.ROUTE_PACKETS_PER_SECOND);
        private final TokenBucket handshakes = new TokenBucket(
                NetworkLimits.HANDSHAKE_PACKET_BURST, NetworkLimits.HANDSHAKE_PACKETS_PER_SECOND);
        private final TokenBucket sessionMissing = new TokenBucket(8, 2);
        private final TokenBucket announcements = new TokenBucket(
                NetworkLimits.ANNOUNCEMENT_BURST, NetworkLimits.ANNOUNCEMENTS_PER_SECOND);
        private final ProfileTrafficBudget profiles = ProfileTrafficBudget.connection();
        private long violationWindow = System.nanoTime();
        private int violations;

        private Session(PeerConnection connection, HelloSession localHello, String expectedNodeId,
                BooleanSupplier allowed, Consumer<String> authenticatedHandler) {
            this.connection = connection;
            this.localHello = localHello;
            this.expectedNodeId = expectedNodeId;
            this.allowed = allowed;
            this.authenticatedHandler = authenticatedHandler;
        }
    }
}
