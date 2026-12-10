package io.github.q7nm.sencentra.app;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.spec.X509EncodedKeySpec;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import tools.jackson.databind.ObjectMapper;

import io.github.q7nm.sencentra.app.notifications.NotificationService;
import io.github.q7nm.sencentra.app.offline.OfflineDeliveryService;
import io.github.q7nm.sencentra.app.offline.OfflineInboxService;
import io.github.q7nm.sencentra.app.profile.ProfileCache;
import io.github.q7nm.sencentra.app.profile.ProfileCacheStorage;
import io.github.q7nm.sencentra.app.profile.ProfileDetails;
import io.github.q7nm.sencentra.app.profile.ProfileExchange;
import io.github.q7nm.sencentra.app.profile.ProfileRefreshQueue;
import io.github.q7nm.sencentra.app.profile.ProfileService;
import io.github.q7nm.sencentra.backup.BackupService;
import io.github.q7nm.sencentra.concurrent.ShutdownWait;
import io.github.q7nm.sencentra.config.AppPaths;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.config.preferences.AppearanceTheme;
import io.github.q7nm.sencentra.config.preferences.NetworkPreferences;
import io.github.q7nm.sencentra.files.offline.OfflineFileService;
import io.github.q7nm.sencentra.files.storage.FileProgressStorage;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.transfer.FileTransferService;
import io.github.q7nm.sencentra.files.transfer.LiveFileTransferService;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.MessagingService;
import io.github.q7nm.sencentra.messaging.MessagingService.E2ESessionAccess;
import io.github.q7nm.sencentra.messaging.typing.TypingService;
import io.github.q7nm.sencentra.network.discovery.LanDiscoveryService;
import io.github.q7nm.sencentra.network.discovery.LanPeer;
import io.github.q7nm.sencentra.network.discovery.NetworkAddresses;
import io.github.q7nm.sencentra.network.dispatch.PacketDispatcher;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.relay.StorageCapacityService;
import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.network.transport.PeerConnection;
import io.github.q7nm.sencentra.network.transport.TransportDialer;
import io.github.q7nm.sencentra.network.transport.TransportListener;
import io.github.q7nm.sencentra.network.transport.netty.NettyTransport;
import io.github.q7nm.sencentra.peer.Neighbor;
import io.github.q7nm.sencentra.peer.PeerAddress;
import io.github.q7nm.sencentra.peer.PeerInfo;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.peer.exchange.PeerAnnouncementService;
import io.github.q7nm.sencentra.peer.exchange.PeerExchangeService;
import io.github.q7nm.sencentra.peer.reconnect.ReconnectService;
import io.github.q7nm.sencentra.privacy.PrivacyService;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.RouteRequirements;
import io.github.q7nm.sencentra.protocol.codec.FrameCodec;
import io.github.q7nm.sencentra.protocol.payload.messaging.DataPayload;
import io.github.q7nm.sencentra.protocol.payload.storage.StorageCapacityPayload;
import io.github.q7nm.sencentra.routing.FileRouteService;
import io.github.q7nm.sencentra.routing.RelayPolicy;
import io.github.q7nm.sencentra.routing.Route;
import io.github.q7nm.sencentra.routing.RouteDiscoveryService;
import io.github.q7nm.sencentra.routing.RouteProbeService;
import io.github.q7nm.sencentra.routing.RoutingTable;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.session.AuthService;
import io.github.q7nm.sencentra.security.session.E2ESessionCoordinator;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.session.EndToEndHandshakeService;
import io.github.q7nm.sencentra.security.session.HelloService;
import io.github.q7nm.sencentra.security.session.KeyAgreementService;
import io.github.q7nm.sencentra.security.session.KeyConfirmationService;
import io.github.q7nm.sencentra.security.session.ReceiveKeys;
import io.github.q7nm.sencentra.security.session.SessionKeys;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;
import io.github.q7nm.sencentra.storage.directory.ContactStorage;
import io.github.q7nm.sencentra.storage.directory.NeighborStorage;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;
import io.github.q7nm.sencentra.storage.maintenance.StorageMaintenance;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import io.github.q7nm.sencentra.storage.offline.OfflineImportStorage;
import io.github.q7nm.sencentra.storage.offline.OfflineKeyStorage;
import io.github.q7nm.sencentra.storage.offline.OfflinePlacementStorage;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

public final class NodeRuntime implements AutoCloseable {

    private final NodeIdentity identity;
    private final VaultManager vaultManager;
    private final BackupService backupService;
    private final NetworkStatistics statistics = new NetworkStatistics();
    private final AppEventBus events = new AppEventBus();
    private final BoundedTasks connectionTasks = new BoundedTasks("sencentra-direct-connect", 4, 32);
    private final String advertisedHost;
    private final InetAddress bindAddress;
    private final PeerStorage peerStorage;
    private final SettingsStorage settingsStorage;
    private final PrivacyService privacy;
    private final ProfileService profileService;
    private final NotificationService notifications;
    private final RelayStorage relayStorage;
    private final StorageCapacityService storageCapacity;
    private final PeerAnnouncementService announcementService;
    private final ConnectionManager connectionManager;
    private final PeerManager peerManager;
    private final RoutingTable routingTable;
    private final RouteDiscoveryService routeDiscoveryService;
    private final RouteProbeService routeProbeService;
    private final RelayPolicy relayPolicy;
    private final FileRouteService fileRouteService;
    private final PacketDispatcher packetDispatcher;
    private final E2ESessionCoordinator sessionCoordinator;
    private final EndToEndHandshakeService handshakeService;
    private final HistoryEncryptionService historyEncryptionService;
    private final OfflineInboxService offlineInbox;
    private final ChatService chatService;
    private final TypingService typingService;
    private final ProfileExchange profileExchange;
    private int profileRefreshOffset;
    private final ProfileRefreshQueue profileRefresh = new ProfileRefreshQueue();
    private final FileTransferService fileTransfers;
    private final FileOperations fileOperations;
    private final LiveFileTransferService liveFiles;
    private final OfflineFileService offlineFiles;
    private final ContactStorage contactStorage;
    private final ContactService contactService;
    private final TransportListener tcpServer;
    private final TransportDialer tcpClient;
    private final PeerConnections peerConnections;
    private final ReconnectService reconnectService;
    private final LanDiscoveryService lanDiscovery;
    private volatile boolean lanEnabled;
    private List<String> lastAdvertisedAddresses = List.of();
    private final StorageMaintenance storageMaintenance;
    private final NetworkMaintenance maintenance = new NetworkMaintenance();

    private volatile boolean closed;
    private final ShutdownWait.Once shutdown = new ShutdownWait.Once();

    public NodeRuntime(NodeIdentity identity, int port, String bindHost, String advertisedHost,
            VaultManager vaultManager) throws IOException, SQLException, GeneralSecurityException {
        this(identity, port, bindHost, advertisedHost, vaultManager, AppPaths.getDataDirectory());
    }

    NodeRuntime(NodeIdentity identity, int port, String bindHost, String advertisedHost, VaultManager vaultManager,
            Path directory) throws IOException, SQLException, GeneralSecurityException {

        if (vaultManager == null || !vaultManager.isUnlocked()) {
            throw new IllegalArgumentException("An unlocked vault is required");
        }

        if (identity == null || identity.keyPair() == null) {
            throw new IllegalArgumentException("Identity must not be null");
        }

        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid port");
        }

        if (advertisedHost != null && advertisedHost.isBlank()) {
            throw new IllegalArgumentException("Advertised host must not be empty");
        }

        this.identity = identity;
        this.vaultManager = vaultManager;
        this.advertisedHost = advertisedHost;
        this.bindAddress = NetworkAddresses.resolveBind(bindHost);

        AppPaths.initialize(directory);

        DatabaseManager databaseManager = new DatabaseManager(AppPaths.prepareDatabase(directory));
        databaseManager.initializeRuntime();

        this.peerStorage = new PeerStorage(databaseManager);
        this.contactStorage = new ContactStorage(databaseManager);
        this.peerStorage
                .deleteExpiredAddresses(System.currentTimeMillis() - PeerAnnouncementService.ADDRESS_TTL_MILLIS);
        this.settingsStorage = new SettingsStorage(databaseManager);
        this.privacy = new PrivacyService(identity.nodeId(), settingsStorage, contactStorage);
        this.profileService = new ProfileService(identity.nodeId(), settingsStorage, vaultManager,
                () -> events.publish(new AppEvent.ProfileChanged()));
        this.notifications = new NotificationService(settingsStorage);
        this.relayStorage = new RelayStorage(databaseManager, settingsStorage);
        this.lanEnabled = Boolean.parseBoolean(settingsStorage.findSetting("lan_discovery_enabled").orElse("true"));
        this.relayPolicy = new RelayPolicy(Long.parseLong(settingsStorage.findSetting("max_relay_file_bytes")
                .orElse(Long.toString(RelayPolicy.DEFAULT_FILE_BYTES))));
        relayPolicy.setContacts(id -> {
            try {
                return contactStorage.find(id).isPresent();
            } catch (SQLException e) {
                return false;
            }
        });
        String textRelay = settingsStorage.findSetting("text_relay_policy").orElse("1:1:0:0");
        try {
            String[] values = textRelay.split(":", -1);
            if (values.length != 4 || !values[0].equals("1") || !values[1].matches("[01]")
                    || !values[2].matches("[01]"))
                throw new IllegalArgumentException("Invalid relay policy");
            relayPolicy.setTextPolicy(new RelayPolicy.TextPolicy(values[1].equals("1"), values[2].equals("1"),
                    Long.parseLong(values[3])));
        } catch (IllegalArgumentException e) {
            relayPolicy.setTextPolicy(new RelayPolicy.TextPolicy(false, true, 0));
        }
        String avoided = settingsStorage.findSetting("relay_avoided_nodes").orElse("");
        if (!avoided.isEmpty())
            relayPolicy.setAvoidedNodes(Set.of(avoided.split(",", -1)));
        relayStorage.setMessageAdmission(relayPolicy::allowsText);
        MessageStorage messageStorage = new MessageStorage(databaseManager);
        this.connectionManager = new ConnectionManager();
        this.peerManager = new PeerManager(connectionManager, identity.nodeId());
        this.routingTable = new RoutingTable(identity.nodeId(), statistics);
        routingTable.setPathPolicy(relayPolicy::permitsPath);

        ObjectMapper objectMapper = JsonDecoding.createMapper();
        FrameCodec frameCodec = new FrameCodec(statistics);
        this.storageCapacity = new StorageCapacityService(identity, peerManager, objectMapper, relayStorage);

        HelloService helloService = new HelloService();
        AuthService authService = new AuthService();

        String profileName = settingsStorage.findSetting("profile_name").orElse(null);
        this.announcementService = new PeerAnnouncementService(identity, peerStorage,
                () -> NetworkAddresses.advertised(bindAddress, advertisedHost), port, profileName);

        OfflineEncryptionService offlineEncryption = new OfflineEncryptionService(identity, vaultManager);
        OfflineKeyStorage offlineKeys = new OfflineKeyStorage(databaseManager);
        PeerExchangeService peerExchangeService = new PeerExchangeService(identity, announcementService, objectMapper,
                offlineKeys, offlineEncryption.publicBundle());

        this.routeDiscoveryService = new RouteDiscoveryService(identity.nodeId(), peerManager, routingTable,
                objectMapper, relayPolicy);

        this.routeProbeService = new RouteProbeService(identity.nodeId(), peerManager, routingTable, objectMapper,
                statistics, relayPolicy);
        this.fileRouteService = new FileRouteService(routingTable, routeDiscoveryService, routeProbeService);

        this.packetDispatcher = new PacketDispatcher(identity, helloService, authService, peerManager, routingTable,
                peerStorage, peerExchangeService, routeDiscoveryService, routeProbeService, objectMapper, statistics,
                storageCapacity);

        packetDispatcher.getDataRoutingService().setFileRelayPolicy(relayPolicy);
        packetDispatcher.getDataRoutingService().setFileRelayBytesPerSecond(
                loadFileRate("file_relay_bytes_per_second", NetworkLimits.DEFAULT_FILE_RELAY_BYTES_PER_SECOND));
        packetDispatcher.getDataRoutingService().setTextSourceVerifier(packet -> {
            try {
                var known = peerStorage.findPeerById(packet.sourceId());
                if (known.isEmpty())
                    return false;
                byte[] encoded = known.get().publicKey();
                if (!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded))
                        .equals(packet.sourceId()))
                    return false;
                var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
                DataPayload payload = JsonDecoding.<DataPayload>tree(objectMapper, packet.payload(), DataPayload.class);
                return packet.requestId().equals(payload.messageId())
                        && new MessageSignatureService().verify(key, payload.messageId(), packet.sourceId(),
                                packet.destinationId(), payload.encryptedPayload(), payload.signature());
            } catch (Exception e) {
                return false;
            }
        });

        this.handshakeService = new EndToEndHandshakeService(identity, helloService, authService,
                new KeyAgreementService(), new KeyConfirmationService(), peerStorage);

        this.sessionCoordinator = new E2ESessionCoordinator(identity, handshakeService,
                packetDispatcher.getDataRoutingService(), objectMapper);

        byte[] historyKey = vaultManager.deriveKey("history");
        try {
            this.historyEncryptionService = new HistoryEncryptionService(historyKey);
        } finally {
            Arrays.fill(historyKey, (byte) 0);
        }

        OfflineDeliveryService offlineDelivery = new OfflineDeliveryService(identity.nodeId(), peerManager,
                storageCapacity, offlineEncryption, offlineKeys, historyEncryptionService,
                new OfflinePlacementStorage(databaseManager), objectMapper);
        offlineDelivery.setRelayAllowed(id -> !relayPolicy.avoids(id));

        var sessionAccess = new E2ESessionAccess() {

            @Override
            public Optional<SessionKeys> findSession(String remoteNodeId) {
                return sessionCoordinator.findSession(remoteNodeId);
            }

            @Override
            public Optional<ReceiveKeys> findReceiveKeys(String remoteNodeId) {
                return sessionCoordinator.findReceiveKeys(remoteNodeId);
            }

            @Override
            public boolean hasSession(String remoteNodeId) {
                return sessionCoordinator.hasSession(remoteNodeId);
            }
        };
        MessagingService messagingService = new MessagingService(identity, sessionAccess,
                packetDispatcher.getDataRoutingService(), peerStorage, messageStorage, new EncryptionService(),
                historyEncryptionService, new MessageSignatureService(), objectMapper);

        messagingService.setPrivacy(privacy);
        FileSpool fileSpool = FileSpool.open(databaseManager, identity.nodeId(), vaultManager);
        this.fileTransfers = new FileTransferService(identity.nodeId(), fileSpool, messageStorage, contactStorage,
                messagingService, () -> events.publish(new AppEvent.FileTransfersChanged()));
        fileTransfers.recover();
        var fileProgress = new FileProgressStorage(databaseManager);
        this.liveFiles = new LiveFileTransferService(identity.nodeId(), fileSpool, fileProgress, messagingService,
                fileRouteService, packetDispatcher.getDataRoutingService(), objectMapper,
                () -> events.publish(new AppEvent.FileTransfersChanged()));
        liveFiles.setRelaySendBytesPerSecond(
                loadFileRate("relay_send_bytes_per_second", NetworkLimits.DEFAULT_RELAY_SEND_BYTES_PER_SECOND));
        this.fileOperations = new FileOperations(fileTransfers, liveFiles,
                () -> events.publish(new AppEvent.FileOperationsChanged()));
        this.offlineFiles = new OfflineFileService(identity, peerManager, databaseManager, fileSpool, fileProgress,
                messagingService, liveFiles, storageCapacity,
                () -> events.publish(new AppEvent.FileTransfersChanged()));
        offlineFiles.setRelayAllowed(id -> !relayPolicy.avoids(id));
        messagingService.setFileOffersChanged(() -> events.publish(new AppEvent.FileTransfersChanged()));

        this.typingService = new TypingService(identity.nodeId(), sessionAccess,
                packetDispatcher.getDataRoutingService(), objectMapper,
                () -> events.publish(new AppEvent.TypingChanged()));

        typingService.setPrivacy(privacy);
        this.profileExchange = new ProfileExchange(identity, profileService, contactStorage, peerStorage, sessionAccess,
                packetDispatcher.getDataRoutingService(), objectMapper,
                new ProfileCacheStorage(databaseManager, vaultManager, identity.nodeId()),
                () -> events.publish(new AppEvent.ProfileChanged()));

        profileExchange.setPrivacy(privacy);
        this.chatService = new ChatService(routeDiscoveryService, routingTable, routeProbeService, sessionCoordinator,
                messagingService, offlineDelivery, typingService, this::connectKnownPeer);
        this.offlineInbox = new OfflineInboxService(peerManager, storageCapacity.downloads(),
                storageCapacity.receipts(), offlineEncryption, messagingService,
                new OfflineImportStorage(databaseManager), objectMapper);

        this.contactService = new ContactService(identity.nodeId(), contactStorage, peerStorage,
                peerManager::isConnected, chatService);
        contactService.subscribe(() -> {
            events.publish(new AppEvent.DirectoryChanged());
            messagingService.notifyConversationsChanged();
        });
        messagingService.subscribeConversations(() -> events.publish(new AppEvent.ConversationsChanged()));
        messagingService.setMessageHandler(message -> {
            events.publish(new AppEvent.MessageReceived(message));
            notifications.incomingMessage(message)
                    .ifPresent(notice -> events.publish(new AppEvent.NotificationRequested(notice)));
        });
        messagingService.setIncomingFileHandler(file -> notifications.incomingFile(file)
                .ifPresent(notice -> events.publish(new AppEvent.NotificationRequested(notice))));
        messagingService.setDeliveryHandler(messageId -> events.publish(new AppEvent.MessageDelivered(messageId)));
        routingTable.setChangeHandler(() -> events.publish(new AppEvent.RoutesChanged()));
        packetDispatcher.setPeerChangeHandler(() -> {
            contactService.notifyChanged();
            events.publish(new AppEvent.NetworkChanged());
        });
        handshakeService.setPeerChangeHandler(contactService::notifyChanged);

        packetDispatcher.setPeerDisconnectedHandler(typingService::clearPeer);
        sessionCoordinator.setDataHandler(packet -> {
            if (packet.type() == PacketType.TYPING)
                typingService.receive(packet);
            else if (packet.type() == PacketType.PROFILE_QUERY || packet.type() == PacketType.PROFILE_RESULT)
                profileExchange.receive(packet);
            else if (LiveFileTransferService.handles(packet.type()))
                liveFiles.receive(packet);
            else
                messagingService.handleDelivered(packet);
        });
        packetDispatcher.setLocalDeliveryHandler(sessionCoordinator::handleDelivered);

        Predicate<InetSocketAddress> endpointAllowed = endpoint -> !NetworkAddresses
                .isLocalListener(endpoint.getAddress(), endpoint.getPort(), bindAddress, port);
        NettyTransport transport = new NettyTransport(port, bindAddress, frameCodec, packet -> {
        }, this::handleNetworkError, this::prepareConnection, 5000, endpointAllowed);
        this.tcpServer = transport;
        this.tcpClient = transport;

        this.reconnectService = new ReconnectService(new NeighborStorage(databaseManager), peerManager::isConnected,
                this::restoreNeighbor);
        this.lanDiscovery = new LanDiscoveryService(identity, port, bindAddress, peerManager::isConnected,
                this::connectLanPeer, () -> events.publish(new AppEvent.NetworkChanged()));
        this.peerConnections = new PeerConnections(contactStorage, peerStorage, peerManager, lanDiscovery,
                reconnectService, () -> !closed,
                (address, allowed, authenticated, timeout) -> tcpClient.connect(address.host(), address.port(),
                        candidate -> prepareConnection(candidate, address.nodeId(), allowed, authenticated), timeout),
                () -> events.publish(new AppEvent.NetworkChanged()));
        this.backupService = new BackupService(databaseManager, directory.resolve("keys").resolve("identity.bin"),
                directory, identity.nodeId(), vaultManager);
        storageMaintenance = new StorageMaintenance(databaseManager, fileSpool, backupService, () -> {
            messagingService.notifyConversationsChanged();
            events.publish(new AppEvent.FileTransfersChanged());
        });
        fileOperations.setMaintenance(storageMaintenance);
    }

    public void start() throws IOException {
        if (closed) {
            throw new IllegalStateException("Node runtime is closed");
        }

        tcpServer.start();
        if (lanEnabled) {
            try {
                lanDiscovery.start();
            } catch (IOException | RuntimeException exception) {
                System.err.println("[sencentra] LAN discovery unavailable: " + exception.getMessage());
            }
        }
        reconnectService.start();
        maintenance.start(this::expireNetworkState, typingService::expire, profileExchange::expire,
                this::cleanupRelayStorage, this::refreshContactProfiles, packetDispatcher::pingPeers,
                this::refreshPeerAnnouncements, storageMaintenance::optimizeIfIdle);
        chatService.start();
        offlineInbox.start();
        fileTransfers.start();
        liveFiles.start();
        offlineFiles.start();
        backupService.start();
        events.publish(new AppEvent.NetworkChanged());
    }

    private void expireNetworkState() {
        routingTable.removeExpiredRoutes();
        routeDiscoveryService.removeExpiredRequests();
        handshakeService.removeExpiredHandshakes();
        connectionManager.removeExpiredAdmissions();
    }

    private void cleanupRelayStorage() {
        try {
            relayStorage.cleanupExpired();
        } catch (SQLException exception) {
            System.err.println("[sencentra] Relay storage cleanup failed");
        }
    }

    private void refreshPeerAnnouncements() {
        try {
            var current = getAdvertisedAddresses();
            if (!current.equals(lastAdvertisedAddresses)) {
                packetDispatcher.announceToPeers();
                lastAdvertisedAddresses = current;
            }
        } catch (Exception exception) {
            System.err.println("[sencentra] Address refresh failed: " + exception.getClass().getSimpleName());
        }
        packetDispatcher.flushPeerUpdates();
    }

    public void prioritizePeerProfiles(Collection<String> peers) {
        if (!closed)
            profileRefresh.offer(peers);
    }

    private void refreshContactProfiles() {
        if (closed)
            return;
        try {
            profileRefresh.offerBackground(getConnectedPeerIds());
            var page = contactService.getContacts("", 16, profileRefreshOffset);
            var reachable = new ArrayList<String>();
            for (var contact : page) {
                String peer = contact.nodeId();
                if (!privacy.isBlocked(peer)
                        && (contact.directlyConnected() || chatService.findRoute(peer).isPresent()))
                    reachable.add(peer);
            }
            profileRefreshOffset = page.size() < 16 ? 0 : profileRefreshOffset + page.size();
            profileRefresh.offerBackground(reachable);
        } catch (Exception _) {
            profileRefreshOffset = 0;
        }
        profileRefresh.tick(peer -> !privacy.isBlocked(peer) && !identity.nodeId().equals(peer),
                this::requestPeerProfile);
    }

    public BackupService getBackupService() {
        return backupService;
    }

    public void connect(String host, int port) throws IOException {
        if (!tcpServer.isRunning()) {
            throw new IllegalStateException("Node is not running");
        }

        tcpClient.connect(host, port, candidate -> prepareConnection(candidate, null, () -> !closed, peerId -> {
            try {
                reconnectService.remember(new Neighbor(peerId, host, port));
                events.publish(new AppEvent.NetworkChanged());
            } catch (SQLException exception) {
                System.err.println("[sencentra] Cannot save neighbor: " + exception.getMessage());
            }
        }), 5000);
    }

    public void disconnect(String peerId) throws SQLException {
        if (peerId == null || !NodeIdentity.isCanonicalId(peerId)) {
            throw new IllegalArgumentException("Invalid node ID");
        }
        lanDiscovery.suppress(peerId);
        reconnectService.forget(peerId);
        peerManager.unregisterPeer(peerId);
        events.publish(new AppEvent.NetworkChanged());
    }

    public boolean isLanDiscoveryEnabled() {
        return lanEnabled;
    }

    public boolean isLanDiscoveryRunning() {
        return lanDiscovery.isRunning();
    }

    public List<LanPeer> getLanPeers() {
        return lanDiscovery.getPeers();
    }

    public synchronized void setLanDiscoveryEnabled(boolean enabled) throws IOException, SQLException {
        if (closed || !tcpServer.isRunning()) {
            throw new IllegalStateException("Node is not running");
        }
        if (enabled) {
            lanDiscovery.start();
            try {
                settingsStorage.saveSetting("lan_discovery_enabled", "true");
            } catch (SQLException exception) {
                if (!lanEnabled)
                    lanDiscovery.stop();
                throw exception;
            }
        } else {
            settingsStorage.saveSetting("lan_discovery_enabled", "false");
            lanDiscovery.stop();
        }
        lanEnabled = enabled;
        events.publish(new AppEvent.NetworkChanged());
    }

    public List<Neighbor> getNeighbors() {
        return reconnectService.getNeighbors();
    }

    public boolean isConnected(String peerId) {
        return peerManager.isConnected(peerId);
    }

    public Optional<NetworkEndpoint> getConnectedEndpoint(String peerId) {
        return peerManager.getConnection(peerId).flatMap(connection -> {
            if (!(connection.remoteAddress() instanceof InetSocketAddress address) || address.getAddress() == null
                    || address.getPort() == 0 || !connection.isOpen())
                return Optional.empty();
            return Optional
                    .<NetworkEndpoint>of(new NetworkEndpoint(address.getAddress().getHostAddress(), address.getPort()));
        });
    }

    public List<NetworkEndpoint> getKnownEndpoints(String peerId) throws SQLException {
        var addresses = new LinkedHashSet<NetworkEndpoint>();
        if (getNodeId().equals(peerId)) {
            int port = getPort();
            if (port > 0) {
                for (String host : getAdvertisedAddresses())
                    addresses.add(new NetworkEndpoint(host, port));
            }
        } else {
            var manual = contactStorage.find(peerId).orElse(null);
            if (manual != null && manual.manualHost() != null && manual.manualPort() != null)
                addresses.add(new NetworkEndpoint(manual.manualHost(), manual.manualPort()));
            for (LanPeer peer : lanDiscovery.getPeers()) {
                if (peer.nodeId().equals(peerId))
                    addresses.add(new NetworkEndpoint(peer.host(), peer.port()));
            }
            for (PeerAddress address : peerStorage.findAddresses(peerId))
                addresses.add(new NetworkEndpoint(address.host(), address.port()));
            reconnectService.find(peerId)
                    .ifPresent(neighbor -> addresses.add(new NetworkEndpoint(neighbor.host(), neighbor.port())));
        }
        return List.copyOf(addresses);
    }

    public List<String> getConnectedPeerIds() {
        return peerManager.getConnectedPeerIds().stream().sorted().toList();
    }

    public List<PeerInfo> getKnownPeers() throws SQLException {
        return peerStorage.findAllPeers();
    }

    public void renamePeer(String peerId, String nickname) throws SQLException {
        contactService.renameContact(peerId, nickname);
    }

    public void setProfileName(String profileName) throws Exception {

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
        events.publish(new AppEvent.ProfileChanged());
        packetDispatcher.announceToPeers();
    }

    public RelayStorage.Capacity getRelayStorageCapacity() throws SQLException, IOException {
        return relayStorage.capacity();
    }

    public void setRelayStorageLimits(long totalBytes, long fileBytes) throws SQLException {
        relayStorage.setLimits(totalBytes, fileBytes);
        events.publish(new AppEvent.NetworkChanged());
    }

    public CompletableFuture<StorageCapacityPayload> queryRelayStorage(String peerId) {
        return storageCapacity.query(peerId);
    }

    public RelayPolicy.TextPolicy getTextRelayPolicy() {
        return relayPolicy.textPolicy();
    }

    public Set<String> getAvoidedRelays() {
        return relayPolicy.avoidedNodes();
    }

    public synchronized void setTextRelayPolicy(RelayPolicy.TextPolicy next) throws SQLException {
        Objects.requireNonNull(next);
        settingsStorage.saveSetting("text_relay_policy", "1:" + (next.enabled() ? "1" : "0") + ":"
                + (next.contactsOnly() ? "1" : "0") + ":" + next.bytesPerSecond());
        relayPolicy.setTextPolicy(next);
        routingTable.notifyQualityChanged();
    }

    public synchronized void setAvoidedRelay(String id, boolean avoided) throws SQLException {
        if (id == null || !NodeIdentity.isCanonicalId(id) || identity.nodeId().equals(id))
            throw new IllegalArgumentException("Invalid relay ID");
        var next = new TreeSet<>(relayPolicy.avoidedNodes());
        if (avoided)
            next.add(id);
        else
            next.remove(id);
        if (next.size() > 16)
            throw new IllegalArgumentException("Maximum 16 excluded intermediaries");
        settingsStorage.saveSetting("relay_avoided_nodes", String.join(",", next));
        relayPolicy.setAvoidedNodes(next);
        routingTable.removeExpiredRoutes();
        routingTable.notifyQualityChanged();
    }

    private long loadFileRate(String key, long fallback) throws SQLException {
        var stored = settingsStorage.findSetting(key);
        if (stored.isEmpty())
            return fallback;
        try {
            return NetworkLimits.validateFileRelayRate(Long.parseLong(stored.get()));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    public long getFileRelayBytesPerSecond() {
        return packetDispatcher.getDataRoutingService().getFileRelayBytesPerSecond();
    }

    public synchronized void setFileRelayBytesPerSecond(long bytesPerSecond) throws SQLException {
        NetworkLimits.validateFileRelayRate(bytesPerSecond);
        settingsStorage.saveSetting("file_relay_bytes_per_second", Long.toString(bytesPerSecond));
        packetDispatcher.getDataRoutingService().setFileRelayBytesPerSecond(bytesPerSecond);
    }

    public long getRelaySendBytesPerSecond() {
        return liveFiles.getRelaySendBytesPerSecond();
    }

    public synchronized void setRelaySendBytesPerSecond(long bytesPerSecond) throws SQLException {
        NetworkLimits.validateFileRelayRate(bytesPerSecond);
        settingsStorage.saveSetting("relay_send_bytes_per_second", Long.toString(bytesPerSecond));
        liveFiles.setRelaySendBytesPerSecond(bytesPerSecond);
    }

    public long getMaxRelayFileBytes() throws SQLException {
        return relayPolicy.getMaxFileBytes();
    }

    public synchronized void setMaxRelayFileBytes(long bytes) throws SQLException {
        if (bytes < 0 || bytes > 1024L * 1024 * 1024 * 1024) {
            throw new IllegalArgumentException("Invalid relay file limit");
        }
        settingsStorage.saveSetting("max_relay_file_bytes", Long.toString(bytes));
        relayPolicy.setMaxFileBytes(bytes);
        routingTable.notifyQualityChanged();
    }

    public CompletionStage<Optional<ProfileDetails>> requestPeerProfile(String peerId) {
        return profileExchange.request(peerId, () -> chatService.prepareConversation(peerId));
    }

    public Optional<ProfileDetails> getCachedPeerProfile(String peerId) {
        return profileExchange.cached(peerId);
    }

    public ProfileCache.Observation observePeerProfile(String peerId) {
        return profileExchange.observe(peerId);
    }

    public ProfileService getProfileService() {
        return profileService;
    }

    public String getProfileName() throws SQLException {
        return settingsStorage.findSetting("profile_name").orElse(null);
    }

    public String getPeerLabel(String peerId) throws SQLException {
        return contactService.getLabel(peerId);
    }

    public ContactService getContactService() {
        return contactService;
    }

    public NetworkStatistics.Snapshot getNetworkStatistics() {
        return statistics.snapshot();
    }

    public Optional<NetworkStatistics.RouteMetrics> getRouteMetrics(List<String> path) {
        return statistics.findRouteMetrics(path);
    }

    public double getRouteScore(Route route) {
        return routingTable.score(route);
    }

    public List<Route> getRoutes() {
        return routingTable.getAllRoutes();
    }

    public CompletableFuture<List<Route>> findFileRoutes(String destinationId, long fileBytes,
            List<String> excludedNodes) {
        if (destinationId == null || !NodeIdentity.isCanonicalId(destinationId)
                || identity.nodeId().equals(destinationId)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid destination"));
        }
        var requirements = new RouteRequirements(fileBytes, excludedNodes);
        if (!requirements.requiresFileRelay() || requirements.excludedNodes().contains(identity.nodeId())
                || requirements.excludedNodes().contains(destinationId)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid file route requirements"));
        }
        return connectKnownPeer(destinationId).handle((connected, error) -> {
            routeDiscoveryService.findDirectRoute(destinationId);
            return destinationId;
        }).thenCompose(id -> fileRouteService.findRoutes(id, requirements.fileBytes(), requirements.excludedNodes()));
    }

    public String discoverRoute(String destinationId) throws IOException {
        return routeDiscoveryService.discoverRoute(destinationId);
    }

    public CompletableFuture<Boolean> probeRoute(String destinationId, int rank) throws IOException {
        List<Route> candidates = routingTable.findRoutes(destinationId);
        if (rank < 1 || rank > candidates.size()) {
            throw new IllegalArgumentException("Route rank is not available");
        }
        Route route = candidates.get(rank - 1);
        return routeProbeService.probeRoute(route);
    }

    public NotificationService getNotificationService() {
        return notifications;
    }

    public long droppedApplicationEvents() {
        return events.droppedDetails();
    }

    public Runnable subscribe(Consumer<AppEvent> listener) {
        return events.subscribe(listener);
    }

    public FileOperations getFileOperations() {
        return fileOperations;
    }

    public FileTransferService getFileTransfers() {
        return fileTransfers;
    }

    public PrivacyService.Preferences getPrivacyPreferences() {
        return privacy.preferences();
    }

    public Set<String> getBlockedPeers() {
        return privacy.blockedPeers();
    }

    public void configurePrivacy(PrivacyService.Preferences next) throws Exception {
        chatService.configurePrivacy(next);
        events.publish(new AppEvent.TypingChanged());
    }

    public void setBlocked(String peer, boolean blocked) throws Exception {
        chatService.blockPeer(peer, blocked);
        if (blocked)
            profileExchange.forgetBlocked(peer);
        events.publish(new AppEvent.DirectoryChanged());
        events.publish(new AppEvent.ProfileChanged());
    }

    public ChatService getChatService() {
        return chatService;
    }

    public void changeMasterPassword(char[] currentPassword, char[] newPassword)
            throws IOException, GeneralSecurityException {
        synchronized (vaultManager) {
            if (closed)
                throw new IllegalStateException("Node runtime is closed");
            vaultManager.changePassword(currentPassword, newPassword);
        }
    }

    public String getNodeId() {
        return identity.nodeId();
    }

    public String getAdvertisedHost() {
        List<String> addresses = getAdvertisedAddresses();
        return addresses.isEmpty() ? "none" : String.join(", ", addresses);
    }

    public List<String> getAdvertisedAddresses() {
        return NetworkAddresses.advertised(bindAddress, advertisedHost);
    }

    public void setAppearanceTheme(AppearanceTheme theme) throws SQLException {
        theme.save(settingsStorage);
    }

    public NetworkPreferences getNetworkPreferences() throws SQLException {
        return NetworkPreferences.load(settingsStorage);
    }

    public void setNetworkPreferences(NetworkPreferences next) throws Exception {
        Objects.requireNonNull(next);
        var bind = NetworkAddresses.resolveBind(next.bindHost());
        if (bind != null && !bind.isLoopbackAddress() && NetworkInterface.getByInetAddress(bind) == null)
            throw new IllegalArgumentException("Bind address is not present on this device");
        next.save(settingsStorage);
    }

    public String getBindHost() {
        return bindAddress == null ? "all interfaces" : bindAddress.getHostAddress();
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
        return connectionTasks.submit(() -> peerConnections.connectPeer(destinationId, null));
    }

    private boolean connectLanPeer(LanPeer peer, BooleanSupplier permitted) {
        return peerConnections.connectLanPeer(peer, permitted);
    }

    private boolean restoreNeighbor(Neighbor neighbor) {
        return peerConnections.restoreNeighbor(neighbor);
    }

    private void prepareConnection(PeerConnection connection) {
        prepareConnection(connection, null, () -> !closed, peerId -> {
        });
    }

    private void prepareConnection(PeerConnection connection, String expectedNodeId, BooleanSupplier allowed,
            Consumer<String> authenticated) {
        try {
            if (closed || !allowed.getAsBoolean()) {
                throw new IllegalStateException("Connection no longer requested");
            }
            connection.enableKeepAlive();
            connection.setReadTimeoutMillis(NetworkLimits.HANDSHAKE_TIMEOUT_MILLIS);
            connection.setCloseHandler(connectionManager::removeConnection);
            connectionManager.addConnection(connection);
            packetDispatcher.attach(connection, expectedNodeId, allowed, authenticated);
        } catch (IOException | RuntimeException exception) {
            connection.close();
            throw new IllegalStateException("Cannot prepare connection", exception);
        }
    }

    private void handleNetworkError(Throwable error) {
        if (!closed) {
            String message = error.getMessage();

            System.err.println(
                    "[sencentra] Network error: " + (message == null ? error.getClass().getSimpleName() : message));
        }
    }

    @Override
    public void close() {
        ShutdownWait.requireExternalThread();
        if (tcpServer instanceof NettyTransport transport)
            transport.requireExternalShutdownThread();
        shutdown.run(this::closeResources);
    }

    private void closeResources() {
        synchronized (this) {
            closed = true;
        }
        ShutdownWait.stopAll(offlineFiles::stop, maintenance::stop, lanDiscovery::close, reconnectService::close,
                connectionTasks::close, tcpServer::close, connectionManager::closeAll, peerManager::closeAll,
                chatService::close, backupService::close, events::close, fileOperations::close, typingService::close,
                profileRefresh::close, profileExchange::close, offlineInbox::close, fileTransfers::stop,
                offlineFiles::close, liveFiles::close);
        ShutdownWait.finish("background operations", ShutdownWait.named("chat delivery", chatService::awaitTermination),
                ShutdownWait.named("connection tasks", connectionTasks::awaitTermination),
                ShutdownWait.named("maintenance", maintenance::awaitTermination),
                ShutdownWait.named("offline inbox", offlineInbox::awaitTermination),
                ShutdownWait.named("profile exchange", profileExchange::awaitTermination),
                ShutdownWait.named("reconnect", reconnectService::awaitTermination),
                ShutdownWait.named("LAN discovery", lanDiscovery::awaitTermination),
                ShutdownWait.named("typing notifications", typingService::awaitTermination),
                ShutdownWait.named("application events", events::awaitTermination));
        fileTransfers.close();
        handshakeService.close();
        historyEncryptionService.close();
    }
}
