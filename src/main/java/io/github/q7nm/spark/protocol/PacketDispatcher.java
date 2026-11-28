package io.github.q7nm.spark.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.network.PeerConnection;
import io.github.q7nm.spark.peer.PeerExchangeService;
import io.github.q7nm.spark.peer.PeerManager;
import io.github.q7nm.spark.routing.DataRoutingService;
import io.github.q7nm.spark.routing.RouteDiscoveryService;
import io.github.q7nm.spark.routing.RouteProbeService;
import io.github.q7nm.spark.routing.RoutingTable;
import io.github.q7nm.spark.security.AuthService;
import io.github.q7nm.spark.security.HelloService;
import io.github.q7nm.spark.security.HelloSession;
import io.github.q7nm.spark.security.VerifiedHello;
import io.github.q7nm.spark.storage.PeerStorage;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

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
            ObjectMapper objectMapper) {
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

        this.dataRoutingService = new DataRoutingService(
                identity.nodeId(),
                peerManager,
                routingTable,
                this::deliverLocal);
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

    private volatile Runnable peerChangeHandler = () -> {};

    public void setPeerChangeHandler(Runnable handler) {
        this.peerChangeHandler = java.util.Objects.requireNonNull(handler);
    }

    public void attach(PeerConnection connection) {
        attach(connection, null);
    }

    public void attach(PeerConnection connection, String expectedNodeId) {
        attach(connection, expectedNodeId, () -> true, peerId -> {});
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

        HelloPayload payload = objectMapper.treeToValue(
                packet.payload(),
                HelloPayload.class);

        if (!payload.nodeId().equals(packet.sourceId())) {
            throw new SecurityException("HELLO source mismatch");
        }

        VerifiedHello remoteHello = helloService.verifyHello(payload);

        if (session.expectedNodeId != null
                && !session.expectedNodeId.equals(payload.nodeId())) {
            throw new SecurityException("Connected node does not match expected Node ID");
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

        AuthPayload auth = objectMapper.treeToValue(
                packet.payload(),
                AuthPayload.class);

        authService.verifyAuth(
                auth,
                session.remoteHello,
                session.localHello.payload());

        String peerId = session.remoteHello.payload().nodeId();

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
            }
            peerChangeHandler.run();
        });

        peerManager.registerAuthenticatedPeer(peerId, session.connection);
        session.peerId = peerId;

        if (!session.allowed.getAsBoolean()) {
            session.connection.close();
            return;
        }

        session.connection.getSocket().setSoTimeout(45_000);
        session.authenticatedHandler.accept(peerId);
        peerChangeHandler.run();
        sendPeerLists(session.connection, peerId);
        broadcastPeerList(peerId);
    }

    private void handleAuthenticated(Session session, Packet packet)
            throws Exception {

        String peerId = session.peerId;

        switch (packet.type()) {
            case PEER_ANNOUNCE -> {
                if (peerExchangeService.processAnnouncementPacket(packet, peerId)) {
                    peerChangeHandler.run();
                    broadcastPeerList(peerId);
                }
            }
            case PEER_LIST -> {
                if (!peerExchangeService.processPeerListPacket(packet, peerId).isEmpty()) {
                    peerChangeHandler.run();
                    broadcastPeerList(peerId);
                }
            }
            case ROUTE_REQUEST -> routeDiscoveryService.processRouteRequest(packet, peerId);
            case ROUTE_REPLY -> routeDiscoveryService.processRouteReply(packet, peerId);
            case PROBE -> routeProbeService.processProbe(packet, peerId);
            case PROBE_ACK -> routeProbeService.processProbeAck(packet, peerId);
            case DATA, DELIVERY_ACK, E2E_HELLO, E2E_HELLO_REPLY, E2E_AUTH, E2E_READY ->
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
            if (connection == null) continue;
            try {
                connection.send(createPacket(PacketType.PING, peerId, null));
            } catch (IOException | RuntimeException exception) {
                connection.close();
            }
        }
    }

    public void announceToPeers() throws Exception {
        broadcastPeerList(null);
    }

    private void broadcastPeerList(String excludedPeerId) throws Exception {
        for (String peerId : peerManager.getConnectedPeerIds()) {
            if (peerId.equals(excludedPeerId)) {
                continue;
            }

            PeerConnection connection = peerManager.getConnection(peerId).orElse(null);

            if (connection == null || connection.isClosed()) {
                continue;
            }

            sendPeerLists(connection, peerId);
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

        System.err.println("[spark] " + packet.type() + " from " + peer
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
