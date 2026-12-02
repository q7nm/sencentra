package io.github.q7nm.spark.app;

import io.github.q7nm.spark.app.notifications.NotificationService;
import io.github.q7nm.spark.app.privacy.PrivacyService;
import io.github.q7nm.spark.app.profile.ProfileCache;
import io.github.q7nm.spark.app.profile.ProfileDetails;
import io.github.q7nm.spark.app.profile.ProfileService;
import io.github.q7nm.spark.backup.BackupApi;
import io.github.q7nm.spark.config.NetworkPreferences;
import io.github.q7nm.spark.network.discovery.LanPeer;
import io.github.q7nm.spark.network.metrics.NetworkStatistics;
import io.github.q7nm.spark.peer.Neighbor;
import io.github.q7nm.spark.peer.PeerInfo;
import io.github.q7nm.spark.protocol.payload.storage.StorageCapacityPayload;
import io.github.q7nm.spark.routing.RelayPolicy;
import io.github.q7nm.spark.routing.Route;
import io.github.q7nm.spark.storage.relay.RelayStorage;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

public interface NodeApi {
    void prioritizePeerProfiles(Collection<String> peers);

    BackupApi getBackupService();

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

    Set<String> getAvoidedRelays();

    void setTextRelayPolicy(RelayPolicy.TextPolicy next) throws SQLException;

    void setAvoidedRelay(String id,boolean avoided) throws SQLException;

    long getMaxRelayFileBytes() throws SQLException;

    void setMaxRelayFileBytes(long bytes) throws SQLException;

    CompletionStage<Optional<ProfileDetails>> requestPeerProfile(String peerId);

    Optional<ProfileDetails> getCachedPeerProfile(String peerId);

    ProfileCache.Observation observePeerProfile(String peerId);

    ProfileService getProfileService();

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

    NotificationService getNotificationService();

    Runnable subscribe(Consumer<AppEvent> listener);

    FileApi getFileOperations();

    PrivacyService.Preferences getPrivacyPreferences();

    Set<String> getBlockedPeers();

    void configurePrivacy(PrivacyService.Preferences next) throws Exception;

    void setBlocked(String peer,boolean blocked) throws Exception;

    ChatApi getChatService();

    void changeMasterPassword(char[] currentPassword,char[] newPassword) throws IOException,GeneralSecurityException;

    String getNodeId();

    String getAdvertisedHost();

    List<String> getAdvertisedAddresses();

    NetworkPreferences getNetworkPreferences() throws SQLException;

    void setNetworkPreferences(NetworkPreferences next) throws Exception;

    String getBindHost();

    int getPort();

    int getConnectedPeerCount();

    int getKnownPeerCount() throws SQLException;

    int getRouteCount();

    boolean isRunning();
}
