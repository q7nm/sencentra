package io.github.q7nm.spark.app;

import io.github.q7nm.spark.files.transfer.FileTransferService;
import io.github.q7nm.spark.network.metrics.NetworkStatistics;
import io.github.q7nm.spark.network.discovery.LanPeer;
import io.github.q7nm.spark.peer.Neighbor;
import io.github.q7nm.spark.peer.PeerInfo;
import io.github.q7nm.spark.routing.Route;
import io.github.q7nm.spark.routing.RelayPolicy;
import io.github.q7nm.spark.storage.relay.RelayStorage;
import io.github.q7nm.spark.protocol.payload.storage.StorageCapacityPayload;
import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.Optional;
import java.util.function.Consumer;

public interface NodeApi {
    void prioritizePeerProfiles(java.util.Collection<String> peers);

    io.github.q7nm.spark.backup.BackupService getBackupService();

    void connect(String host, int port) throws IOException;

    void disconnect(String peerId) throws SQLException;

    boolean isLanDiscoveryEnabled();

    boolean isLanDiscoveryRunning();

    List<LanPeer> getLanPeers();

    void setLanDiscoveryEnabled(boolean enabled) throws IOException, SQLException;

    List<Neighbor> getNeighbors();

    boolean isConnected(String peerId);

    List<String> getConnectedPeerIds();

    List<PeerInfo> getKnownPeers() throws SQLException;

    void renamePeer(String peerId, String nickname) throws SQLException;

    void setProfileName(String profileName) throws Exception;

    RelayStorage.Capacity getRelayStorageCapacity() throws SQLException, IOException;

    void setRelayStorageLimits(long totalBytes, long fileBytes) throws SQLException;

    CompletableFuture<StorageCapacityPayload> queryRelayStorage(String peerId);

    RelayPolicy.TextPolicy getTextRelayPolicy();

    java.util.Set<String> getAvoidedRelays();

    void setTextRelayPolicy(RelayPolicy.TextPolicy next) throws SQLException;

    void setAvoidedRelay(String id,boolean avoided) throws SQLException;

    long getMaxRelayFileBytes() throws SQLException;

    void setMaxRelayFileBytes(long bytes) throws SQLException;

    java.util.concurrent.CompletionStage<Optional<io.github.q7nm.spark.app.profile.ProfileDetails>> requestPeerProfile(String peerId);

    Optional<io.github.q7nm.spark.app.profile.ProfileDetails> getCachedPeerProfile(String peerId);

    io.github.q7nm.spark.app.profile.ProfileCache.Observation observePeerProfile(String peerId);

    io.github.q7nm.spark.app.profile.ProfileService getProfileService();

    String getProfileName() throws SQLException;

    String getPeerLabel(String peerId) throws SQLException;

    ContactService getContactService();

    NetworkStatistics.Snapshot getNetworkStatistics();

    List<NetworkStatistics.RouteMetrics> getRouteMetrics();

    Optional<NetworkStatistics.RouteMetrics> getRouteMetrics(List<String> path);

    double getRouteScore(Route route);

    List<Route> getRoutes();

    CompletableFuture<List<Route>> findFileRoutes(String destinationId, long fileBytes, List<String> excludedNodes);

    String discoverRoute(String destinationId) throws IOException;

    CompletableFuture<Boolean> probeRoute(String destinationId) throws IOException;

    CompletableFuture<Boolean> probeRoute(String destinationId, int rank) throws IOException;

    io.github.q7nm.spark.app.notifications.NotificationService getNotificationService();

    Runnable subscribe(Consumer<AppEvent> listener);

    FileOperations getFileOperations();

    FileTransferService getFileTransfers();

    io.github.q7nm.spark.app.privacy.PrivacyService.Preferences getPrivacyPreferences();

    java.util.Set<String> getBlockedPeers();

    void configurePrivacy(io.github.q7nm.spark.app.privacy.PrivacyService.Preferences next) throws Exception;

    void setBlocked(String peer,boolean blocked) throws Exception;

    ChatService getChatService();

    void changeMasterPassword(char[] currentPassword,char[] newPassword) throws IOException,java.security.GeneralSecurityException;

    String getNodeId();

    String getAdvertisedHost();

    List<String> getAdvertisedAddresses();

    io.github.q7nm.spark.config.NetworkPreferences getNetworkPreferences() throws SQLException;

    void setNetworkPreferences(io.github.q7nm.spark.config.NetworkPreferences next) throws Exception;

    String getBindHost();

    int getPort();

    int getConnectedPeerCount();

    int getKnownPeerCount() throws SQLException;

    int getRouteCount();

    boolean isRunning();
}
