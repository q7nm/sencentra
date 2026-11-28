package io.github.q7nm.spark.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.messaging.MessagingService;
import io.github.q7nm.spark.network.ConnectionManager;
import io.github.q7nm.spark.network.PeerConnection;
import io.github.q7nm.spark.network.TcpClient;
import io.github.q7nm.spark.network.TcpServer;
import io.github.q7nm.spark.peer.PeerAnnouncementService;
import io.github.q7nm.spark.peer.PeerExchangeService;
import io.github.q7nm.spark.peer.PeerManager;
import io.github.q7nm.spark.peer.PeerInfo;
import io.github.q7nm.spark.peer.PeerAddress;
import io.github.q7nm.spark.protocol.FrameCodec;
import io.github.q7nm.spark.protocol.PacketDispatcher;
import io.github.q7nm.spark.routing.Route;
import io.github.q7nm.spark.routing.RouteDiscoveryService;
import io.github.q7nm.spark.routing.RouteProbeService;
import io.github.q7nm.spark.routing.RoutingTable;
import io.github.q7nm.spark.security.AuthService;
import io.github.q7nm.spark.security.E2ESessionCoordinator;
import io.github.q7nm.spark.security.EncryptionService;
import io.github.q7nm.spark.security.EndToEndHandshakeService;
import io.github.q7nm.spark.security.HelloService;
import io.github.q7nm.spark.security.HistoryEncryptionService;
import io.github.q7nm.spark.security.VaultManager;
import io.github.q7nm.spark.security.KeyAgreementService;
import io.github.q7nm.spark.security.KeyConfirmationService;
import io.github.q7nm.spark.security.MessageSignatureService;
import io.github.q7nm.spark.storage.DatabaseManager;
import io.github.q7nm.spark.storage.ContactStorage;
import io.github.q7nm.spark.storage.MessageStorage;
import io.github.q7nm.spark.storage.PeerStorage;
import io.github.q7nm.spark.storage.SettingsStorage;
import io.github.q7nm.spark.config.AppPaths;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.Optional;

public final class NodeRuntime implements AutoCloseable {

    private final NodeIdentity identity;
    private final String advertisedHost;
    private final PeerStorage peerStorage;
    private final SettingsStorage settingsStorage;
    private final PeerAnnouncementService announcementService;
    private final ConnectionManager connectionManager;
    private final PeerManager peerManager;
    private final RoutingTable routingTable;
    private final RouteDiscoveryService routeDiscoveryService;
    private final RouteProbeService routeProbeService;
    private final PacketDispatcher packetDispatcher;
    private final E2ESessionCoordinator sessionCoordinator;
    private final HistoryEncryptionService historyEncryptionService;
    private final ChatService chatService;
    private final ContactStorage contactStorage;
    private final ContactService contactService;
    private final TcpServer tcpServer;
    private final TcpClient tcpClient;

    private volatile boolean closed;

    public NodeRuntime(
            NodeIdentity identity,
            int port,
            String advertisedHost,
            VaultManager vaultManager) throws IOException, SQLException, java.security.GeneralSecurityException {

        if (vaultManager == null || !vaultManager.isUnlocked()) {
            throw new IllegalArgumentException("An unlocked vault is required");
        }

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

        DatabaseManager databaseManager = new DatabaseManager();
        databaseManager.initialize();

        this.peerStorage = new PeerStorage(databaseManager);
        this.contactStorage = new ContactStorage(databaseManager);
        this.peerStorage.deleteExpiredAddresses(
                System.currentTimeMillis() - PeerAnnouncementService.ADDRESS_TTL_MILLIS);
        this.settingsStorage = new SettingsStorage(databaseManager);
        MessageStorage messageStorage = new MessageStorage(databaseManager);
        this.connectionManager = new ConnectionManager();
        this.peerManager = new PeerManager(connectionManager);
        this.routingTable = new RoutingTable(identity.nodeId());

        ObjectMapper objectMapper = new ObjectMapper();
        FrameCodec frameCodec = new FrameCodec();

        HelloService helloService = new HelloService();
        AuthService authService = new AuthService();

        String profileName = settingsStorage.findSetting("profile_name").orElse(null);
        this.announcementService = new PeerAnnouncementService(
                identity,
                peerStorage,
                advertisedHost,
                port,
                profileName);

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
                new KeyConfirmationService(),
                peerStorage);

        this.sessionCoordinator = new E2ESessionCoordinator(
                identity,
                handshakeService,
                packetDispatcher.getDataRoutingService(),
                objectMapper);

        byte[] historyKey = vaultManager.deriveKey("history");
        try {
            this.historyEncryptionService = new HistoryEncryptionService(historyKey);
        } finally {
            Arrays.fill(historyKey, (byte) 0);
        }

        MessagingService messagingService = new MessagingService(
                identity,
                sessionCoordinator::findSession,
                packetDispatcher.getDataRoutingService(),
                peerStorage,
                messageStorage,
                new EncryptionService(),
                historyEncryptionService,
                new MessageSignatureService(),
                objectMapper);

        this.chatService = new ChatService(
                routeDiscoveryService,
                routingTable,
                routeProbeService,
                sessionCoordinator,
                messagingService,
                this::connectKnownPeer);

        this.contactService = new ContactService(identity.nodeId(), contactStorage,
                peerStorage, peerManager::isConnected, chatService);
        packetDispatcher.setPeerChangeHandler(contactService::notifyChanged);
        handshakeService.setPeerChangeHandler(contactService::notifyChanged);

        sessionCoordinator.setDataHandler(messagingService::handleDelivered);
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
        chatService.start();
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

    public List<PeerInfo> getKnownPeers()
            throws SQLException {
        return peerStorage.findAllPeers();
    }

    public void renamePeer(String peerId, String nickname)
            throws SQLException {
        contactService.renameContact(peerId, nickname);
    }

    public void setProfileName(String profileName)
            throws Exception {

        String normalizedName = profileName == null ? null : profileName.trim();

        if (normalizedName != null && normalizedName.isEmpty()) {
            normalizedName = null;
        }

        if (normalizedName != null && normalizedName.length() > 64) {
            throw new IllegalArgumentException("Profile name must not exceed 64 characters");
        }

        if (normalizedName == null) {
            settingsStorage.deleteSetting("profile_name");
        } else {
            settingsStorage.saveSetting("profile_name", normalizedName);
        }

        announcementService.setDisplayName(normalizedName);
        packetDispatcher.announceToPeers();
    }

    public String getProfileName()
            throws SQLException {
        return settingsStorage.findSetting("profile_name").orElse(null);
    }


    public String getPeerLabel(String peerId) throws SQLException {
        return contactService.getLabel(peerId);
    }

    public ContactService getContactService() {
        return contactService;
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

    public ChatService getChatService() {
        return chatService;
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

    private CompletableFuture<Boolean> connectKnownPeer(String destinationId) {
        return CompletableFuture.supplyAsync(() -> {
            if (peerManager.isConnected(destinationId)) {
                return true;
            }

            try {
                List<PeerAddress> addresses = new java.util.ArrayList<>();
                var manual = contactStorage.find(destinationId).orElse(null);

                if (manual != null && manual.manualHost() != null) {
                    addresses.add(new PeerAddress(destinationId,
                            manual.manualHost(), manual.manualPort(), null));
                }

                for (PeerAddress address : peerStorage.findAddresses(destinationId)) {
                    if (addresses.stream().noneMatch(candidate ->
                            candidate.host().equals(address.host())
                                    && candidate.port() == address.port())) {
                        addresses.add(address);
                    }
                }

                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
                for (PeerAddress address : addresses) {
                    if (closed || Thread.currentThread().isInterrupted()) {
                        return false;
                    }
                    if (peerManager.isConnected(destinationId)) {
                        return true;
                    }
                    long remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                            deadline - System.nanoTime());
                    if (remaining <= 0) {
                        break;
                    }

                    if (tryConnectAddress(destinationId, address, deadline,
                            (int) Math.min(3000, remaining))) {
                        return true;
                    }
                }
                return peerManager.isConnected(destinationId);
            } catch (SQLException exception) {
                throw new CompletionException(exception);
            }
        });
    }

    private boolean tryConnectAddress(String nodeId, PeerAddress address,
            long overallDeadline, int timeout) {
        PeerConnection connection;
        try {
            connection = tcpClient.connect(address.host(), address.port(),
                    candidate -> prepareConnection(candidate, nodeId), timeout);
        } catch (IOException | RuntimeException exception) {
            return false;
        }

        long deadline = Math.min(overallDeadline,
                System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3));
        boolean accepted = false;
        try {
            while (!closed && !connection.isClosed() && System.nanoTime() < deadline) {
                if (peerManager.getConnection(nodeId).orElse(null) == connection) {
                    accepted = true;
                    markAddressSuccessful(nodeId, address);
                    return true;
                }
                if (peerManager.isConnected(nodeId)) {
                    return true;
                }
                Thread.sleep(25);
            }
            return peerManager.isConnected(nodeId);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (!accepted && peerManager.getConnection(nodeId).orElse(null) != connection) {
                connection.close();
            }
        }
    }

    private void markAddressSuccessful(String nodeId, PeerAddress address) {
        try {
            peerStorage.updateAddressLastSuccessful(nodeId, address.host(),
                    address.port(), System.currentTimeMillis());
        } catch (SQLException exception) {
            System.err.println("[spark] Cannot update peer address: " + exception.getMessage());
        }
    }

    private void prepareConnection(PeerConnection connection) {
        prepareConnection(connection, null);
    }

    private void prepareConnection(PeerConnection connection, String expectedNodeId) {
        connectionManager.addConnection(connection);
        try {
            packetDispatcher.attach(connection, expectedNodeId);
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
        chatService.close();
        tcpServer.close();
        peerManager.closeAll();
        connectionManager.closeAll();
        historyEncryptionService.close();
    }
}
