package io.github.q7nm.spark.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.network.ConnectionManager;
import io.github.q7nm.spark.network.PeerConnection;
import io.github.q7nm.spark.network.TcpClient;
import io.github.q7nm.spark.network.TcpServer;
import io.github.q7nm.spark.peer.PeerAnnouncementService;
import io.github.q7nm.spark.peer.PeerExchangeService;
import io.github.q7nm.spark.peer.PeerManager;
import io.github.q7nm.spark.protocol.FrameCodec;
import io.github.q7nm.spark.routing.Route;
import io.github.q7nm.spark.routing.RouteDiscoveryService;
import io.github.q7nm.spark.routing.RouteProbeService;
import io.github.q7nm.spark.routing.RoutingTable;
import io.github.q7nm.spark.security.AuthService;
import io.github.q7nm.spark.security.EndToEndHandshakeService;
import io.github.q7nm.spark.security.HelloService;
import io.github.q7nm.spark.security.KeyAgreementService;
import io.github.q7nm.spark.security.KeyConfirmationService;
import io.github.q7nm.spark.storage.DatabaseManager;
import io.github.q7nm.spark.storage.PeerStorage;
import io.github.q7nm.spark.util.AppPaths;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public final class NodeRuntime implements AutoCloseable {

    private final NodeIdentity identity;
    private final String advertisedHost;
    private final DatabaseManager databaseManager;
    private final PeerStorage peerStorage;
    private final ConnectionManager connectionManager;
    private final PeerManager peerManager;
    private final RoutingTable routingTable;
    private final RouteDiscoveryService routeDiscoveryService;
    private final RouteProbeService routeProbeService;
    private final PacketDispatcher packetDispatcher;
    private final TcpServer tcpServer;
    private final TcpClient tcpClient;

    private volatile boolean closed;

    public NodeRuntime(
            NodeIdentity identity,
            int port,
            String advertisedHost) throws IOException, SQLException {

        if (identity == null || identity.keyPair() == null) {
            throw new IllegalArgumentException("Identity must not be null");
        }

        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid port");
        }

        if (advertisedHost == null || advertisedHost.isBlank()) {
            throw new IllegalArgumentException("Advertised host must not be empty");
        }

        this.identity = identity;
        this.advertisedHost = advertisedHost;

        AppPaths.initialize();

        this.databaseManager = new DatabaseManager();
        databaseManager.initialize();

        this.peerStorage = new PeerStorage(databaseManager);
        this.connectionManager = new ConnectionManager();
        this.peerManager = new PeerManager(connectionManager);
        this.routingTable = new RoutingTable(identity.nodeId());

        ObjectMapper objectMapper = new ObjectMapper();
        FrameCodec frameCodec = new FrameCodec();

        HelloService helloService = new HelloService();
        AuthService authService = new AuthService();

        PeerAnnouncementService announcementService = new PeerAnnouncementService(
                identity,
                peerStorage,
                advertisedHost,
                port,
                null);

        PeerExchangeService peerExchangeService = new PeerExchangeService(
                identity,
                announcementService,
                objectMapper);

        this.routeDiscoveryService = new RouteDiscoveryService(
                identity.nodeId(),
                peerManager,
                routingTable,
                objectMapper);

        this.routeProbeService = new RouteProbeService(
                identity.nodeId(),
                peerManager,
                routingTable,
                objectMapper);

        this.packetDispatcher = new PacketDispatcher(
                identity,
                helloService,
                authService,
                peerManager,
                routingTable,
                peerStorage,
                peerExchangeService,
                routeDiscoveryService,
                routeProbeService,
                objectMapper);

        EndToEndHandshakeService handshakeService = new EndToEndHandshakeService(
                identity,
                helloService,
                authService,
                new KeyAgreementService(),
                new KeyConfirmationService());

        E2ESessionCoordinator sessionCoordinator = new E2ESessionCoordinator(
                identity,
                handshakeService,
                packetDispatcher.getDataRoutingService(),
                objectMapper);

        packetDispatcher.setLocalDeliveryHandler(sessionCoordinator::handleDelivered);

        this.tcpServer = new TcpServer(
                port,
                frameCodec,
                packet -> {
                },
                this::handleNetworkError,
                this::prepareConnection);

        this.tcpClient = new TcpClient(
                frameCodec,
                packet -> {
                },
                this::handleNetworkError,
                this::prepareConnection,
                5000);
    }

    public void start() throws IOException {
        if (closed) {
            throw new IllegalStateException("Node runtime is closed");
        }

        tcpServer.start();
    }

    public void connect(String host, int port) throws IOException {
        if (!tcpServer.isRunning()) {
            throw new IllegalStateException("Node is not running");
        }

        tcpClient.connect(host, port);
    }

    public void disconnect(String peerId) {
        peerManager.unregisterPeer(peerId);
    }

    public boolean isConnected(String peerId) {
        return peerManager.isConnected(peerId);
    }

    public List<String> getConnectedPeerIds() {
        return peerManager.getConnectedPeerIds().stream().sorted().toList();
    }

    public List<io.github.q7nm.spark.model.PeerInfo> getKnownPeers()
            throws SQLException {
        return peerStorage.findAllPeers();
    }

    public List<Route> getRoutes() {
        return routingTable.getAllRoutes();
    }

    public String discoverRoute(String destinationId) throws IOException {
        return routeDiscoveryService.discoverRoute(destinationId);
    }

    public CompletableFuture<Boolean> probeRoute(String destinationId)
            throws IOException {
        return routeProbeService.probeRoute(destinationId);
    }

    public String getNodeId() {
        return identity.nodeId();
    }

    public String getAdvertisedHost() {
        return advertisedHost;
    }

    public int getPort() {
        return tcpServer.getPort();
    }

    public int getConnectedPeerCount() {
        return peerManager.getConnectedPeerCount();
    }

    public int getKnownPeerCount() throws SQLException {
        return peerStorage.findAllPeers().size();
    }

    public int getRouteCount() {
        return routingTable.getRouteCount();
    }

    public boolean isRunning() {
        return tcpServer.isRunning();
    }

    private void prepareConnection(PeerConnection connection) {
        connectionManager.addConnection(connection);

        try {
            packetDispatcher.attach(connection);
        } catch (RuntimeException exception) {
            connection.close();
            throw exception;
        }
    }

    private void handleNetworkError(Throwable error) {
        if (!closed) {
            String message = error.getMessage();

            System.err.println("[spark] Network error: "
                    + (message == null ? error.getClass().getSimpleName() : message));
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }

        closed = true;
        tcpServer.close();
        peerManager.closeAll();
        connectionManager.closeAll();
    }
}
