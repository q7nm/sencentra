package io.github.q7nm.sencentra;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.offline.FileShardHeader;
import io.github.q7nm.sencentra.files.offline.FileShardPlacementStorage;
import io.github.q7nm.sencentra.files.offline.FileShardUploader;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.relay.StorageCapacityService;
import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.network.transport.netty.NettyTestLinks;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.FrameCodec;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

import java.nio.file.Files;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class FileShardUploadCheck {
        public static void main(String[] args) throws Exception {
                var sender = identity();
                var recipient = identity();
                var relay = identity();
                var other = identity();
                var root = Files.createTempDirectory("sencentra-shard-upload-");
                try {
                        var senderDb = new DatabaseManager(root.resolve("sender.db"));
                        var relayDb = new DatabaseManager(root.resolve("relay.db"));
                        senderDb.initialize();
                        relayDb.initialize();
                        var relayStore = new RelayStorage(relayDb, new SettingsStorage(relayDb));
                        var senderStore = new RelayStorage(senderDb, new SettingsStorage(senderDb));
                        var messages = new MessageStorage(senderDb);
                        var placements = new FileShardPlacementStorage(senderDb);
                        var source = root.resolve("file.bin");
                        byte[] original = new byte[4 * FileManifest.CHUNK_BYTES + 17];
                        new SecureRandom().nextBytes(original);
                        Files.write(source, original);
                        try (var vault = new VaultManager(root.resolve("vault.bin"));
                                        var senderConnections = new ConnectionManager();
                                        var relayConnections = new ConnectionManager()) {
                                vault.create("test-file-upload-password".toCharArray());
                                try (var spool = FileSpool.open(senderDb, sender.nodeId(), vault)) {
                                        var senderPeers = new PeerManager(senderConnections, sender.nodeId());
                                        var relayPeers = new PeerManager(relayConnections, relay.nodeId());
                                        var mapper = new ObjectMapper();
                                        var client = new StorageCapacityService(sender, senderPeers, mapper,
                                                        senderStore);
                                        var server = new StorageCapacityService(relay, relayPeers, mapper, relayStore);
                                        var errors = new AtomicReference<Throwable>();
                                        try (var links = new NettyTestLinks(new FrameCodec(new NetworkStatistics()),
                                                        errors::set)) {
                                                var link = links.connect();
                                                var a = link.client();
                                                var r = link.server();
                                                a.setPacketHandler(p -> {
                                                        try {
                                                                client.handle(p, relay.nodeId(), a,
                                                                                relay.keyPair().getPublic());
                                                        } catch (Exception e) {
                                                                errors.set(e);
                                                                throw new IllegalStateException(e);
                                                        }
                                                });
                                                r.setPacketHandler(p -> {
                                                        try {
                                                                server.handle(p, sender.nodeId(), r,
                                                                                sender.keyPair().getPublic());
                                                        } catch (Exception e) {
                                                                errors.set(e);
                                                                throw new IllegalStateException(e);
                                                        }
                                                });
                                                senderPeers.registerAuthenticatedPeer(relay.nodeId(), a);
                                                relayPeers.registerAuthenticatedPeer(sender.nodeId(), r);
                                                var manifest = spool.prepareOutgoing(source, recipient.nodeId(),
                                                                "application/octet-stream");
                                                long now = System.currentTimeMillis();
                                                messages.recordFileOffer(
                                                                new Message(manifest.transferId(), sender.nodeId(),
                                                                                recipient.nodeId(),
                                                                                new byte[0], new byte[] { 1 }, now,
                                                                                "QUEUED", false, true),
                                                                manifest.createdAt());
                                                var uploader = new FileShardUploader(sender, senderPeers, client, spool,
                                                                placements);
                                                require(uploader.placeNext(manifest
                                                                .transferId()) == FileShardUploader.Outcome.DEFERRED,
                                                                "unaccepted file uploaded");
                                                require(relayStore.capacity().allocated() == 0,
                                                                "unaccepted reservation");
                                                messages.recordFileDecision(
                                                                new Message(id(), recipient.nodeId(), sender.nodeId(),
                                                                                new byte[] { 1 },
                                                                                new byte[] { 2 }, now, "RECEIVED",
                                                                                false, true),
                                                                manifest.transferId(), true);
                                                relayStore.setLimits(8 * RelayStorage.MIB, 0);
                                                require(uploader.placeNext(manifest
                                                                .transferId()) == FileShardUploader.Outcome.NO_PLAN,
                                                                "zero file quota ignored");
                                                relayStore.setLimits(8 * RelayStorage.MIB, 4 * RelayStorage.MIB);
                                                require(uploader.placeNext(manifest
                                                                .transferId()) == FileShardUploader.Outcome.STORED,
                                                                "network upload failed: " + errors.get());
                                                var stored = placements.active(manifest.transferId(),
                                                                System.currentTimeMillis());
                                                require(stored.size() == 1
                                                                && stored.getFirst()
                                                                                .state() == FileShardPlacementStorage.State.STORED,
                                                                "durable commit missing");
                                                var h = stored.getFirst().header();
                                                require(h.range().firstChunk() == 0 && h.range().chunkCount() == 5,
                                                                "multi-window shard geometry");
                                                var list = relayStore.listForRecipient(recipient.nodeId(), null);
                                                require(list.size() == 1
                                                                && list.getFirst().kind() == RelayStorage.Kind.FILE,
                                                                "file object unavailable");
                                                require(h.matchesObject(list.getFirst().bytes(),
                                                                list.getFirst().chunkCount()),
                                                                "stored geometry");
                                                require(Arrays.equals(h.encode(),
                                                                relayStore.readChunk(recipient.nodeId(),
                                                                                h.reservationId(), 0).orElseThrow()),
                                                                "header differs");
                                                var digest = new FileShardHeader.Digest(h.range());
                                                for (int i = 0; i < manifest.chunkCount(); i++) {
                                                        byte[] data = relayStore
                                                                        .readChunk(recipient.nodeId(),
                                                                                        h.reservationId(), i + 1)
                                                                        .orElseThrow();
                                                        require(Arrays.equals(data,
                                                                        spool.readCiphertext(manifest.transferId(), i)),
                                                                        "ciphertext changed");
                                                        digest.add(i, data);
                                                }
                                                require(digest.verifies(h), "stored digest");
                                                require(relayStore.readChunk(other.nodeId(), h.reservationId(), 0)
                                                                .isEmpty(), "foreign access");
                                                require(uploader.placeNext(manifest
                                                                .transferId()) == FileShardUploader.Outcome.NO_PLAN,
                                                                "replicated on same relay");
                                                require(placements.confirmed(manifest).isEmpty(),
                                                                "relay commit counted as recipient delivery");
                                                require(Arrays.equals(Files.readAllBytes(source), original),
                                                                "original touched");
                                                require(spool.snapshot(manifest.transferId()).isPresent(),
                                                                "sender spool removed");
                                                relayStore.setLimits(0, 0);
                                                require(relayStore.capacity().allocated() == h.range().objectBytes(),
                                                                "quota reduction evicted file");
                                                relayStore.setLimits(8 * RelayStorage.MIB, 4 * RelayStorage.MIB);

                                                var range = new FileShardHeader.Range(manifest.size(), 0, 1);
                                                byte[] chunk = spool.readCiphertext(manifest.transferId(), 0);
                                                var expected = new FileShardHeader.Digest(range);
                                                expected.add(0, chunk);
                                                long created = System.currentTimeMillis();
                                                var bad = FileShardHeader.create(sender, manifest, id(), relay.nodeId(),
                                                                range, created,
                                                                created + 115_000, expected.finish());
                                                var uploads = client.uploads();
                                                require(uploads.reserve(relay.nodeId(), recipient.nodeId(),
                                                                RelayStorage.Kind.FILE,
                                                                range.objectBytes(), 120_000, bad.reservationId())
                                                                .get(12, TimeUnit.SECONDS).accepted(),
                                                                "test reservation");
                                                require(uploads.append(relay.nodeId(), bad.reservationId(), 0,
                                                                bad.encode())
                                                                .get(12, TimeUnit.SECONDS).accepted(),
                                                                "test header upload");
                                                chunk[chunk.length - 1] ^= 1;
                                                require(uploads.append(relay.nodeId(), bad.reservationId(), 1, chunk)
                                                                .get(12, TimeUnit.SECONDS)
                                                                .accepted(), "test tampered upload");
                                                require(!uploads.commit(relay.nodeId(), bad.reservationId())
                                                                .get(12, TimeUnit.SECONDS)
                                                                .accepted(), "corrupted shard committed");
                                                require(relayStore.readChunk(recipient.nodeId(), bad.reservationId(), 1)
                                                                .isEmpty(),
                                                                "corrupt data exposed");
                                                require(uploads.cancel(relay.nodeId(), bad.reservationId())
                                                                .get(12, TimeUnit.SECONDS)
                                                                .accepted(), "uncommitted cleanup");
                                                require(relayStore.capacity().allocated() == h.range().objectBytes(),
                                                                "failed upload leaked quota");
                                                require(errors.get() == null,
                                                                "network handler failed: " + errors.get());
                                        }
                                }
                        }
                } finally {
                        try (var paths = Files.walk(root)) {
                                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(path);
                        }
                }
                System.out.println("Sencentra authenticated offline file shard network upload checks passed");
        }

        private static NodeIdentity identity() throws Exception {
                var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                return new NodeIdentity(
                                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                                                .digest(pair.getPublic().getEncoded())),
                                pair);
        }

        private static String id() {
                return UUID.randomUUID().toString();
        }

        private static void require(boolean value, String reason) {
                if (!value)
                        throw new AssertionError(reason);
        }
}
