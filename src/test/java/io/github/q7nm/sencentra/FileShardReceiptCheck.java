package io.github.q7nm.sencentra;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.offline.FileShardHeader;
import io.github.q7nm.sencentra.files.offline.FileShardReceipt;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.relay.StorageCapacityService;
import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.network.transport.PeerConnection;
import io.github.q7nm.sencentra.network.transport.netty.NettyTestLinks;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.FrameCodec;
import io.github.q7nm.sencentra.security.offline.OfflineReceipt;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class FileShardReceiptCheck {
        public static void main(String[] args) throws Exception {
                var sender = identity();
                var recipient = identity();
                var relay = identity();
                var foreign = identity();
                var root = Files.createTempDirectory("sencentra-shard-receipt-");
                try {
                        var db = new DatabaseManager(root.resolve("relay.db"));
                        db.initialize();
                        var storage = new RelayStorage(db, new SettingsStorage(db));
                        long now = System.currentTimeMillis();
                        var manifest = new FileManifest(id(), sender.nodeId(), recipient.nodeId(), now,
                                        "sample.bin", "application/octet-stream", 1, "a".repeat(64));
                        var h = store(storage, sender, relay, manifest);
                        var receipt = FileShardReceipt.create(recipient, h);
                        var wrong = FileShardHeader.create(sender, manifest, h.reservationId(), relay.nodeId(),
                                        h.range(), h.createdAt(), h.expiresAt(), new byte[32]);
                        require(!storage.acceptFileReceipt(relay.nodeId(), recipient.nodeId(),
                                        FileShardReceipt.create(recipient, wrong)),
                                        "wrong signed header released storage");
                        reject(() -> storage.acceptFileReceipt(relay.nodeId(), foreign.nodeId(), receipt));
                        reject(() -> storage.acceptFileReceipt(foreign.nodeId(), recipient.nodeId(), receipt));
                        require(!storage.acceptReceipt(relay.nodeId(), recipient.nodeId(),
                                        OfflineReceipt.create(recipient,
                                                        relay.nodeId(), h.reservationId(), manifest.transferId(),
                                                        sender.nodeId())),
                                        "message receipt released file");
                        require(storage.capacity().allocated() == h.range().objectBytes(),
                                        "invalid receipt removed shard");
                        var second = store(storage, sender, relay, manifest);
                        var secondReceipt = FileShardReceipt.create(recipient, second);
                        require(storage.listFileReceipts(sender.nodeId(), null).isEmpty(),
                                        "unimported shard listed as receipt");

                        var senderDb = new DatabaseManager(root.resolve("sender.db"));
                        var recipientDb = new DatabaseManager(root.resolve("recipient.db"));
                        senderDb.initialize();
                        recipientDb.initialize();
                        try (var relayConnections = new ConnectionManager();
                                        var senderConnections = new ConnectionManager();
                                        var recipientConnections = new ConnectionManager()) {
                                var relayPeers = new PeerManager(relayConnections, relay.nodeId());
                                var senderPeers = new PeerManager(senderConnections, sender.nodeId());
                                var recipientPeers = new PeerManager(recipientConnections, recipient.nodeId());
                                var mapper = new ObjectMapper();
                                var server = new StorageCapacityService(relay, relayPeers, mapper, storage);
                                var aService = new StorageCapacityService(sender, senderPeers, mapper,
                                                new RelayStorage(senderDb, new SettingsStorage(senderDb)));
                                var bService = new StorageCapacityService(recipient, recipientPeers, mapper,
                                                new RelayStorage(recipientDb, new SettingsStorage(recipientDb)));
                                var errors = new AtomicReference<Throwable>();
                                try (var links = new NettyTestLinks(new FrameCodec(new NetworkStatistics()),
                                                errors::set)) {
                                        var firstLink = links.connect();
                                        var secondLink = links.connect();
                                        var a = firstLink.client();
                                        var ra = firstLink.server();
                                        var b = secondLink.client();
                                        var rb = secondLink.server();
                                        link(a, ra, sender, relay, senderPeers, relayPeers, aService, server, errors);
                                        link(b, rb, recipient, relay, recipientPeers, relayPeers, bService, server,
                                                        errors);
                                        require(bService.receipts().submitFile(relay.nodeId(), receipt).get(12,
                                                        TimeUnit.SECONDS),
                                                        "network submit");
                                        require(storage.capacity().allocated() == second.range().objectBytes(),
                                                        "quota not released exactly");
                                        require(bService.receipts().submitFile(relay.nodeId(), receipt).get(12,
                                                        TimeUnit.SECONDS),
                                                        "duplicate submit");
                                        require(bService.receipts().submitFile(relay.nodeId(), secondReceipt).get(12,
                                                        TimeUnit.SECONDS),
                                                        "second receipt");
                                        require(storage.capacity().allocated() == 0, "committed bytes retained");
                                        require(storage.listForRecipient(recipient.nodeId(), null).isEmpty(),
                                                        "released object listed");
                                        var page = aService.receipts().listFiles(relay.nodeId(), null).get(12,
                                                        TimeUnit.SECONDS);
                                        require(page.size() == 2, "receipt listing");
                                        require(page.get(0).header().reservationId()
                                                        .compareTo(page.get(1).header().reservationId()) < 0,
                                                        "receipt ordering");
                                        require(aService.receipts()
                                                        .listFiles(relay.nodeId(), page.get(0).header().reservationId())
                                                        .get(12, TimeUnit.SECONDS).size() == 1, "receipt cursor");
                                        require(bService.receipts().listFiles(relay.nodeId(), null)
                                                        .get(12, TimeUnit.SECONDS).isEmpty(),
                                                        "foreign receipt list");
                                        require(aService.receipts().list(relay.nodeId(), null).get(12, TimeUnit.SECONDS)
                                                        .isEmpty(),
                                                        "FILE leaked into MESSAGE list");
                                        for (var item : page) {
                                                var expected = item.header().reservationId().equals(h.reservationId())
                                                                ? h
                                                                : second;
                                                item.verifyFor(expected);
                                        }
                                        require(errors.get() == null, "network error: " + errors.get());
                                }
                        }

                        var reopened = new RelayStorage(db, new SettingsStorage(db));
                        require(reopened.acceptFileReceipt(relay.nodeId(), recipient.nodeId(), receipt),
                                        "receipt lost after restart");
                        require(!reopened.acceptFileReceipt(relay.nodeId(), recipient.nodeId(),
                                        FileShardReceipt.create(recipient, wrong)), "conflicting replay");
                        require(reopened.reserve(sender.nodeId(), recipient.nodeId(), RelayStorage.Kind.MESSAGE, 1,
                                        120_000,
                                        h.reservationId()).isEmpty(), "receipt ID reused across kinds");
                        require(reopened.listFileReceipts(foreign.nodeId(), null).isEmpty(), "foreign direct listing");

                        var messageReservation = reopened
                                        .reserve(sender.nodeId(), recipient.nodeId(), RelayStorage.Kind.MESSAGE, 1,
                                                        120_000)
                                        .orElseThrow();
                        require(reopened.append(sender.nodeId(), messageReservation.id(), 0, new byte[] { 1 }) &&
                                        reopened.commit(sender.nodeId(), messageReservation.id()),
                                        "message storage regression");
                        var fakeHeader = FileShardHeader.create(sender, manifest, messageReservation.id(),
                                        relay.nodeId(),
                                        h.range(), h.createdAt(), h.expiresAt(), h.ciphertextHash());
                        require(!reopened.acceptFileReceipt(relay.nodeId(), recipient.nodeId(),
                                        FileShardReceipt.create(recipient, fakeHeader)), "FILE released MESSAGE");
                        require(reopened.acceptReceipt(relay.nodeId(), recipient.nodeId(),
                                        OfflineReceipt.create(recipient, relay.nodeId(),
                                                        messageReservation.id(), id(), sender.nodeId())),
                                        "message receipt regression");

                        try (var connection = db.getConnection();
                                        var insert = connection.prepareStatement(
                                                        """
                                                                        INSERT INTO relay_file_receipts(reservation_id,sender_id,recipient_id,receipt,expires_at)
                                                                        VALUES(?,?,?,?,?)
                                                                        """)) {
                                for (int i = 0; i < RelayStorage.MAX_RECEIPTS_PER_OWNER - 3; i++) {
                                        insert.setString(1, id());
                                        insert.setString(2, sender.nodeId());
                                        insert.setString(3, recipient.nodeId());
                                        insert.setBytes(4, receipt.encode());
                                        insert.setLong(5, now + 600_000);
                                        insert.addBatch();
                                }
                                insert.executeBatch();
                        }
                        require(reopened.capacityFor(sender.nodeId()).availableSlots() == 0,
                                        "combined receipt owner cap bypass");
                        require(reopened.reserve(sender.nodeId(), recipient.nodeId(), RelayStorage.Kind.MESSAGE, 1,
                                        120_000)
                                        .isEmpty(), "message reserve bypassed shared cap");
                        require(reopened.reserve(sender.nodeId(), recipient.nodeId(), RelayStorage.Kind.FILE, 1,
                                        120_000).isEmpty(),
                                        "file reserve bypassed shared cap");
                        try (var connection = db.getConnection(); var statement = connection.createStatement()) {
                                statement.executeUpdate("UPDATE relay_file_receipts SET expires_at=1");
                        }
                        reopened.cleanupExpired();
                        require(reopened.listFileReceipts(sender.nodeId(), null).isEmpty(), "file receipt expiry");
                        require(reopened.capacityFor(sender.nodeId()).availableSlots() > 0,
                                        "receipt slot not released");
                        require(!reopened.acceptFileReceipt(relay.nodeId(), recipient.nodeId(), receipt),
                                        "expired receipt recreated");
                } finally {
                        try (var paths = Files.walk(root)) {
                                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(path);
                        }
                }
                System.out.println("Sencentra authenticated offline file receipt and relay release checks passed");
        }

        private static FileShardHeader store(RelayStorage storage, NodeIdentity sender, NodeIdentity relay,
                        FileManifest manifest) throws Exception {
                var range = new FileShardHeader.Range(manifest.size(), 0, 1);
                byte[] chunk = new byte[range.ciphertextBytes(0)];
                var digest = new FileShardHeader.Digest(range);
                digest.add(0, chunk);
                long now = System.currentTimeMillis();
                var h = FileShardHeader.create(sender, manifest, id(), relay.nodeId(), range, now, now + 115_000,
                                digest.finish());
                require(storage.reserve(sender.nodeId(), manifest.destinationId(), RelayStorage.Kind.FILE,
                                range.objectBytes(),
                                120_000, h.reservationId()).isPresent(), "reserve fixture");
                require(storage.append(sender.nodeId(), h.reservationId(), 0, h.encode()), "header fixture");
                require(storage.append(sender.nodeId(), h.reservationId(), 1, chunk), "chunk fixture");
                require(storage.commit(sender.nodeId(), h.reservationId(), relay.nodeId()), "commit fixture");
                return h;
        }

        private static void link(PeerConnection a, PeerConnection b, NodeIdentity ia, NodeIdentity ib,
                        PeerManager pa, PeerManager pb, StorageCapacityService sa, StorageCapacityService sb,
                        AtomicReference<Throwable> errors) {
                a.setPacketHandler(p -> {
                        try {
                                sa.handle(p, ib.nodeId(), a, ib.keyPair().getPublic());
                        } catch (Exception e) {
                                errors.set(e);
                                throw new IllegalStateException(e);
                        }
                });
                b.setPacketHandler(p -> {
                        try {
                                sb.handle(p, ia.nodeId(), b, ia.keyPair().getPublic());
                        } catch (Exception e) {
                                errors.set(e);
                                throw new IllegalStateException(e);
                        }
                });
                pa.registerAuthenticatedPeer(ib.nodeId(), a);
                pb.registerAuthenticatedPeer(ia.nodeId(), b);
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

        private static void reject(Action action) throws Exception {
                try {
                        action.run();
                } catch (GeneralSecurityException expected) {
                        return;
                }
                throw new AssertionError("Invalid receipt accepted");
        }

        @FunctionalInterface
        private interface Action {
                void run() throws Exception;
        }
}
