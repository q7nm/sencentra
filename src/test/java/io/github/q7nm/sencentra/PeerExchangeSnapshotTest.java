package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.peer.exchange.PeerAnnouncementService;
import io.github.q7nm.sencentra.peer.exchange.PeerExchangeService;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.peer.PeerListPayload;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;
import io.github.q7nm.sencentra.storage.offline.OfflineKeyStorage;

import tools.jackson.databind.ObjectMapper;

@Tag("component")
@Tag("core-hardening")
@Timeout(180)
final class PeerExchangeSnapshotTest {

    private static NodeIdentity identity() throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return new NodeIdentity(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getPublic().getEncoded())),
                key);
    }

    private static PeerListPayload payload(ObjectMapper mapper, Packet packet) throws Exception {
        return JsonDecoding.tree(mapper, packet.payload(), PeerListPayload.class);
    }

    private static void checkDestinations(List<Packet> packets, NodeIdentity source, NodeIdentity destination) {
        for (Packet packet : packets) {
            assertTrue(packet.type() == PacketType.PEER_LIST && source.nodeId().equals(packet.sourceId())
                    && destination.nodeId().equals(packet.destinationId()), "Incorrect packet identity");
        }
    }

    @Test
    void mergesPeerAnnouncementsAndSnapshots(@TempDir Path root) throws Exception {
        char[] password = "peer-snapshot-password".toCharArray();
        try (var localVault = new VaultManager(root.resolve("local.bin"));
                var remoteVault = new VaultManager(root.resolve("remote.bin"))) {
            localVault.create(password);
            remoteVault.create(password);
            var database = new DatabaseManager(root.resolve("sencentra.db"));
            database.initialize();
            var peers = new PeerStorage(database);
            var keys = new OfflineKeyStorage(database);
            var local = identity();
            var remote = identity();
            var other = identity();
            var localBundle = new OfflineEncryptionService(local, localVault).publicBundle();
            var remoteBundle = new OfflineEncryptionService(remote, remoteVault).publicBundle();
            var reads = new AtomicInteger();
            var announcements = new PeerAnnouncementService(local, peers, () -> {
                reads.incrementAndGet();
                return List.of("127.0.0.1");
            }, 57725, "Original");
            var remoteAnnouncements = new PeerAnnouncementService(remote, peers, () -> List.of("127.0.0.2"), 57725,
                    "Remote");
            assertTrue(announcements.processAnnouncement(remoteAnnouncements.createKnownAnnouncements().getFirst()),
                    "Remote announcement");
            assertTrue(keys.remember(remoteBundle), "Remote bundle");
            var mapper = JsonDecoding.createMapper();
            var exchange = new PeerExchangeService(local, announcements, mapper, keys, localBundle);
            var snapshot = exchange.createPeerListSnapshot();
            announcements.setDisplayName("Updated");
            var forRemote = snapshot.packetsFor(remote.nodeId());
            var forOther = snapshot.packetsFor(other.nodeId());
            assertTrue(reads.get() == 1, "Announcements regenerated for each recipient");
            checkDestinations(forRemote, local, remote);
            checkDestinations(forOther, local, other);
            assertTrue(forRemote.size() == 2 && forOther.size() == 3, "Incorrect recipient key exclusion");
            assertTrue(forRemote.get(0).payload().equals(forOther.get(0).payload()), "Local bundle differs");
            assertTrue(payload(mapper, forRemote.get(0)).offlineKeys().getFirst().nodeId().equals(local.nodeId()),
                    "Missing local bundle");
            assertTrue(forRemote.get(1).payload().equals(forOther.get(1).payload()), "Announcement snapshot differs");
            var shared = payload(mapper, forOther.get(1)).peers();
            assertTrue(shared.size() == 2 && "Original".equals(shared.getFirst().displayName()),
                    "Snapshot changed after creation");
            assertTrue(payload(mapper, forOther.get(2)).offlineKeys().getFirst().nodeId().equals(remote.nodeId()),
                    "Missing third-party bundle");
            var fresh = exchange.createPeerListPackets(other.nodeId());
            assertTrue(
                    reads.get() == 2
                            && "Updated".equals(payload(mapper, fresh.get(1)).peers().getFirst().displayName()),
                    "New exchange reused stale announcements");
        } finally {
            Arrays.fill(password, '\0');
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
    }
}
