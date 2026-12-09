package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.offline.FileShardImportStorage;
import io.github.q7nm.sencentra.files.offline.FileShardImporter;
import io.github.q7nm.sencentra.files.shard.FileShardHeader;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.storage.FileStoragePolicy;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.relay.StorageCapacityService;
import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.network.transport.netty.NettyTestLinks;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.codec.FrameCodec;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

@Tag("integration")
@Tag("file-import")
@Timeout(180)
final class FileShardImportIT {

    @Test
    void resumesImportAndRecordsReceipts(@TempDir Path root) throws Exception {
        var sender = identity();
        var recipient = identity();
        var relay = identity();
        try {
            var aDb = new DatabaseManager(root.resolve("sender.db"));
            var bDb = new DatabaseManager(root.resolve("recipient.db"));
            var rDb = new DatabaseManager(root.resolve("relay.db"));
            aDb.initialize();
            bDb.initialize();
            rDb.initialize();
            var relayStore = new RelayStorage(rDb, new SettingsStorage(rDb));
            var messages = new MessageStorage(bDb);
            var source = root.resolve("original.bin");
            byte[] original = new byte[2 * FileManifest.CHUNK_BYTES + 19];
            new SecureRandom().nextBytes(original);
            Files.write(source, original);
            try (var aVault = new VaultManager(root.resolve("a.vault"));
                    var bVault = new VaultManager(root.resolve("b.vault"));
                    var bConnections = new ConnectionManager();
                    var rConnections = new ConnectionManager()) {
                aVault.create("test-file-source-password".toCharArray());
                bVault.create("test-file-target-password".toCharArray());
                try (var aSpool = FileSpool.open(aDb, sender.nodeId(), aVault);
                        var bSpool = FileSpool.open(bDb, recipient.nodeId(), bVault)) {
                    var bPeers = new PeerManager(bConnections, recipient.nodeId());
                    var rPeers = new PeerManager(rConnections, relay.nodeId());
                    var mapper = JsonDecoding.createMapper();
                    var client = new StorageCapacityService(recipient, bPeers, mapper,
                            new RelayStorage(bDb, new SettingsStorage(bDb)));
                    var server = new StorageCapacityService(relay, rPeers, mapper, relayStore);
                    var errors = new AtomicReference<Throwable>();
                    try (var links = new NettyTestLinks(new FrameCodec(new NetworkStatistics()), errors::set)) {
                        var link = links.connect();
                        var b = link.client();
                        var r = link.server();
                        b.setPacketHandler(p -> {
                            try {
                                client.handle(p, relay.nodeId(), b, relay.keyPair().getPublic());
                            } catch (Exception e) {
                                errors.set(e);
                                throw new IllegalStateException(e);
                            }
                        });
                        r.setPacketHandler(p -> {
                            try {
                                server.handle(p, recipient.nodeId(), r, recipient.keyPair().getPublic());
                            } catch (Exception e) {
                                errors.set(e);
                                throw new IllegalStateException(e);
                            }
                        });
                        bPeers.registerAuthenticatedPeer(relay.nodeId(), b);
                        rPeers.registerAuthenticatedPeer(recipient.nodeId(), r);
                        var manifest = aSpool.prepareOutgoing(source, recipient.nodeId(), "application/octet-stream",
                                FileWorkProgress.NONE);
                        var tail = store(relayStore, sender, relay, manifest, aSpool, 2, 1, false);
                        var head = store(relayStore, sender, relay, manifest, aSpool, 0, 2, false);
                        var bad = store(relayStore, sender, relay, manifest, aSpool, 0, 1, true);
                        var partialBad = store(relayStore, sender, relay, manifest, aSpool, 0, 2, true);
                        var importStorage = new FileShardImportStorage(bDb);
                        var importer = new FileShardImporter(recipient, bSpool, importStorage, client);
                        var tailObject = object(relayStore, recipient, tail);
                        var headObject = object(relayStore, recipient, head);
                        var badObject = object(relayStore, recipient, bad);
                        var partialBadObject = object(relayStore, recipient, partialBad);
                        var changes = new AtomicInteger();
                        long allocated = relayStore.capacity().allocated();
                        assertTrue(importer.importObject(relay.nodeId(), tailObject, () -> {
                        }) == FileShardImporter.Outcome.DEFERRED, "unknown offer imported");
                        assertTrue(relayStore.capacity().allocated() == allocated, "unknown offer released data");
                        long now = System.currentTimeMillis();
                        messages.recordFileOffer(
                                new Message(manifest.transferId(), sender.nodeId(), recipient.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true),
                                manifest.createdAt(), null);
                        byte[] key = aSpool.copyFileKey(manifest.transferId());
                        try {
                            bSpool.acceptIncoming(manifest, key);
                        } finally {
                            Arrays.fill(key, (byte) 0);
                        }
                        assertTrue(importer.importObject(relay.nodeId(), tailObject, () -> {
                        }) == FileShardImporter.Outcome.DEFERRED, "pending offer imported");
                        assertTrue(bSpool.receivedChunks(manifest.transferId()).isEmpty(), "pending bytes stored");
                        messages.recordFileDecision(new Message(id(), recipient.nodeId(), sender.nodeId(), new byte[0],
                                new byte[] { 2 }, now, "QUEUED", false, true), manifest.transferId(), true);
                        try (var connection = bDb.getConnection(); var statement = connection.createStatement()) {
                            statement.executeUpdate("UPDATE file_offers SET destination_paused=1");
                        }
                        assertTrue(importer.importObject(relay.nodeId(), tailObject, () -> {
                        }) == FileShardImporter.Outcome.DEFERRED, "paused import");
                        try (var connection = bDb.getConnection(); var statement = connection.createStatement()) {
                            statement.executeUpdate("UPDATE file_offers SET destination_paused=0");
                        }
                        assertTrue(importer.importObject(relay.nodeId(), tailObject,
                                changes::incrementAndGet) == FileShardImporter.Outcome.IMPORTED, "tail import");
                        assertTrue(changes.get() == 1, "tail progress event missing");
                        assertTrue(
                                bSpool.receivedChunks(manifest.transferId()).cardinality() == 1
                                        && bSpool.receivedChunks(manifest.transferId()).get(2),
                                "out-of-order tail lost");
                        assertTrue(relayStore.capacity().allocated() == allocated - tail.range().objectBytes(),
                                "tail quota not released");
                        assertTrue(bSpool.snapshot(manifest.transferId()).orElseThrow()
                                .state() == FileSpool.State.RECEIVING, "partial marked complete");
                        var storedReceipt = importStorage.find(tail.reservationId(), System.currentTimeMillis())
                                .orElseThrow();
                        storedReceipt.verify();
                        assertTrue(Arrays.equals(storedReceipt.header().encode(), tail.encode()),
                                "Stored receipt header differs from the imported shard");
                        var restartedImports = new FileShardImportStorage(bDb);
                        var restarted = new FileShardImporter(recipient, bSpool, restartedImports, client);
                        assertTrue(
                                restarted.importObject(relay.nodeId(), tailObject,
                                        changes::incrementAndGet) == FileShardImporter.Outcome.IMPORTED,
                                "durable receipt replay");
                        assertTrue(changes.get() == 1, "receipt replay reported new bytes");
                        assertTrue(bSpool.receivedChunks(manifest.transferId()).cardinality() == 1,
                                "duplicate data added");
                        try {
                            restarted.importObject(relay.nodeId(), badObject, changes::incrementAndGet);
                            throw new AssertionError("Invalid AEAD accepted");
                        } catch (GeneralSecurityException expected) {
                        }
                        assertTrue(restartedImports.find(bad.reservationId(), System.currentTimeMillis()).isEmpty(),
                                "invalid receipt created");
                        assertTrue(relayStore.readChunk(recipient.nodeId(), bad.reservationId(), 0).isPresent(),
                                "invalid object released");
                        assertTrue(bSpool.receivedChunks(manifest.transferId()).cardinality() == 1,
                                "invalid bytes stored");
                        assertTrue(changes.get() == 1, "invalid chunk reported progress");
                        try {
                            restarted.importObject(relay.nodeId(), partialBadObject, changes::incrementAndGet);
                            throw new AssertionError("Invalid second chunk accepted");
                        } catch (GeneralSecurityException expected) {
                        }
                        assertTrue(changes.get() == 2, "durable partial import did not report progress");
                        assertTrue(
                                bSpool.receivedChunks(manifest.transferId()).cardinality() == 2
                                        && bSpool.receivedChunks(manifest.transferId()).get(0),
                                "partial valid bytes lost");
                        assertTrue(
                                restartedImports.find(partialBad.reservationId(), System.currentTimeMillis()).isEmpty(),
                                "partial invalid object acknowledged");
                        assertTrue(restarted.importObject(relay.nodeId(), headObject,
                                changes::incrementAndGet) == FileShardImporter.Outcome.IMPORTED, "head import");
                        assertTrue(changes.get() == 3, "duplicate head chunk counted again or final chunk missed");
                        assertTrue(bSpool.snapshot(manifest.transferId()).orElseThrow()
                                .state() == FileSpool.State.COMPLETE, "whole file not verified");
                        assertTrue(!messages.findFileOffer(manifest.transferId()).orElseThrow().delivered(),
                                "shard receipt marked final delivery");
                        var policy = bSpool.policy();
                        bSpool.setPolicy(new FileStoragePolicy(policy.autoAcceptBytes(), policy.quotaBytes(), 1));
                        assertTrue(bSpool.cleanupExpired(System.currentTimeMillis() + 1000) == 0,
                                "retention removed unconfirmed complete file");
                        var output = root.resolve("received.bin");
                        bSpool.export(manifest.transferId(), output, FileWorkProgress.NONE);
                        assertTrue(Arrays.equals(original, Files.readAllBytes(output)), "export mismatch");
                        var finalControl = new Message(id(), recipient.nodeId(), sender.nodeId(), new byte[0],
                                new byte[] { 2 }, System.currentTimeMillis(), "QUEUED", false, true);
                        assertTrue(messages.recordFileCompletion(finalControl, manifest.transferId(),
                                manifest.chunkCount()), "completed spool not queued");
                        assertTrue(messages.findFileOffer(manifest.transferId()).orElseThrow().delivered(),
                                "recipient delivery not committed");
                        assertTrue(messages.findMessageById(finalControl.messageId()).orElseThrow().status()
                                .equals("QUEUED"), "final proof outbox missing");
                        assertTrue(!messages.recordFileCompletion(finalControl, manifest.transferId(),
                                manifest.chunkCount()), "duplicate final proof queued");
                        assertTrue(relayStore.capacity().allocated() == bad.range().objectBytes()
                                + partialBad.range().objectBytes(), "unexpected release");
                        assertTrue(relayStore.listFileReceipts(sender.nodeId(), null).size() == 2, "missing receipts");
                        assertTrue(errors.get() == null, "network failed: " + errors.get());
                        bSpool.discard(manifest.transferId());
                        assertTrue(restartedImports.find(tail.reservationId(), System.currentTimeMillis()).isEmpty(),
                                "receipt survived spool removal");
                        assertTrue(Arrays.equals(original, Files.readAllBytes(output)), "export deleted");
                    }
                }
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
    }

    private static FileShardHeader store(RelayStorage storage, NodeIdentity sender, NodeIdentity relay,
            FileManifest manifest, FileSpool spool, int first, int count, boolean corrupt) throws Exception {
        var range = new FileShardHeader.Range(manifest.size(), first, count);
        var digest = new FileShardHeader.Digest(range);
        byte[][] data = new byte[count][];
        for (int i = 0; i < count; i++) {
            data[i] = spool.readCiphertextBatch(manifest.transferId(), first + i, 1).getFirst();
            if (corrupt && i == count - 1)
                data[i][data[i].length - 1] ^= 1;
            digest.add(first + i, data[i]);
        }
        long now = System.currentTimeMillis();
        var h = FileShardHeader.create(sender, manifest, id(), relay.nodeId(), range, now, now + 115_000,
                digest.finish());
        assertTrue(storage.reserve(sender.nodeId(), manifest.destinationId(), RelayStorage.Kind.FILE,
                range.objectBytes(), 120_000, h.reservationId()).isPresent(), "reserve fixture");
        assertTrue(storage.append(sender.nodeId(), h.reservationId(), 0, h.encode()), "header fixture");
        for (int i = 0; i < count; i++)
            assertTrue(storage.append(sender.nodeId(), h.reservationId(), i + 1, data[i]), "chunk fixture");
        assertTrue(storage.commit(sender.nodeId(), h.reservationId(), relay.nodeId()), "commit fixture");
        return h;
    }

    private static RelayStorage.StoredObject object(RelayStorage storage, NodeIdentity recipient, FileShardHeader h)
            throws Exception {
        return storage.listForRecipient(recipient.nodeId(), null).stream().filter(o -> o.id().equals(h.reservationId()))
                .findFirst().orElseThrow();
    }

    private static NodeIdentity identity() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return new NodeIdentity(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pair.getPublic().getEncoded())),
                pair);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
