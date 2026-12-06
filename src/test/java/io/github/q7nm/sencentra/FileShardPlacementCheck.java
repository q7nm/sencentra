package io.github.q7nm.sencentra;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.offline.FileShardHeader;
import io.github.q7nm.sencentra.files.offline.FileShardPlacementStorage;
import io.github.q7nm.sencentra.files.offline.FileShardPlanner;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.protocol.payload.storage.StorageCapacityPayload;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

import java.nio.file.Files;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

public final class FileShardPlacementCheck {

        private static final long NOW = System.currentTimeMillis();
        private static final long DAY = FileShardHeader.DEFAULT_RETENTION;

        public static void main(String[] args) throws Exception {
                var sender = identity();
                var recipient = identity();
                var relayA = identity();
                var relayB = identity();
                var relayC = identity();
                var manifest = new FileManifest(id(), sender.nodeId(), recipient.nodeId(), NOW,
                                "sample.bin", "application/octet-stream", 4L * FileManifest.CHUNK_BYTES + 7,
                                "a".repeat(64));
                long two = new FileShardHeader.Range(manifest.size(), 0, 2).objectBytes();
                long one = new FileShardHeader.Range(manifest.size(), 0, 1).objectBytes();
                var a = candidate(relayA, two, 1, DAY);
                var b = candidate(relayB, two, 1, DAY);
                var c = candidate(relayC, two, 1, DAY);
                var candidates = List.of(a, b, c);
                var empty = new BitSet();

                long tailBytes = new FileShardHeader.Range(manifest.size(), 4, 1).objectBytes();
                require(FileShardPlanner
                                .choose(manifest, empty, List.of(), List.of(candidate(relayA, tailBytes - 1, 1, DAY)),
                                                NOW)
                                .isEmpty(),
                                "header overhead omitted");
                var tailOnly = FileShardPlanner
                                .choose(manifest, empty, List.of(), List.of(candidate(relayA, one - 1, 1, DAY)), NOW)
                                .orElseThrow();
                require(tailOnly.range().firstChunk() == 4 && tailOnly.range().objectBytes() == tailBytes,
                                "small capacity tail selection");
                require(FileShardPlanner
                                .choose(manifest, empty, List.of(), List.of(candidate(relayA, two, 0, DAY)), NOW)
                                .isEmpty(), "no reservation slot");
                require(FileShardPlanner
                                .choose(manifest, empty, List.of(), List.of(candidate(relayA, two, 1, 59_999)), NOW)
                                .isEmpty(), "short lease");
                var shorter = FileShardPlanner
                                .choose(manifest, empty, List.of(), List.of(candidate(relayA, two, 1, 120_000)), NOW)
                                .orElseThrow();
                require(shorter.retentionMillis() == 120_000 && shorter.range().chunkCount() == 2, "advertised lease");
                require(FileShardPlanner.choose(manifest, empty, List.of(),
                                List.of(candidate(sender, two, 1, DAY), candidate(recipient, two, 1, DAY)), NOW)
                                .isEmpty(),
                                "endpoint relay");
                var all = new BitSet();
                all.set(0, manifest.chunkCount());
                require(FileShardPlanner.choose(manifest, all, List.of(), candidates, NOW).isEmpty(),
                                "confirmed chunks planned");
                var huge = new FileManifest(id(), sender.nodeId(), recipient.nodeId(), NOW, "huge.bin",
                                "application/octet-stream", FileManifest.MAX_FILE_BYTES, "b".repeat(64));
                require(FileShardPlanner
                                .choose(huge, empty, List.of(), List.of(candidate(relayA, 100_000_000, 1, DAY)), NOW)
                                .orElseThrow().range().chunkCount() == 16, "unbounded shard");

                var dir = Files.createTempDirectory("sencentra-shard-placement-");
                try {
                        var db = new DatabaseManager(dir.resolve("test.db"));
                        db.initialize();
                        var messages = new MessageStorage(db);
                        messages.recordFileOffer(new Message(manifest.transferId(), sender.nodeId(), recipient.nodeId(),
                                        new byte[0], new byte[] { 1 }, NOW, "QUEUED", false, true), NOW);
                        var store = new FileShardPlacementStorage(db);
                        var first = FileShardPlanner.choose(manifest, empty, List.of(), candidates, NOW).orElseThrow();
                        var h1 = header(sender, manifest, first.relayId(), first.range(), NOW);
                        require(!store.begin(manifest, h1, NOW), "unaccepted placement");
                        messages.recordFileDecision(
                                        new Message(id(), recipient.nodeId(), sender.nodeId(), new byte[] { 1 },
                                                        new byte[] { 2 }, NOW, "RECEIVED", false, true),
                                        manifest.transferId(), true);
                        require(store.begin(manifest, h1, NOW), "first reservation");
                        require(!store.begin(manifest, h1, NOW), "duplicate reservation");
                        require(!store.begin(manifest, header(sender, manifest, relayC.nodeId(), first.range(), NOW),
                                        NOW),
                                        "replication before primary");
                        store = new FileShardPlacementStorage(db);
                        require(store.active(manifest.transferId(), NOW).size() == 1, "restart lost reservation");
                        require(!store.markStored(h1.reservationId()), "commit skipped");
                        require(store.markCommitting(h1.reservationId(), NOW), "commit intent");
                        require(!store.forgetUncommitted(h1.reservationId()), "ambiguous commit discarded");
                        require(store.markStored(h1.reservationId()), "commit acknowledgement");

                        var remaining = candidates.stream().filter(x -> !x.relayId().equals(first.relayId())).toList();
                        var second = FileShardPlanner.choose(manifest, store.confirmed(manifest),
                                        store.active(manifest.transferId(), NOW), remaining, NOW).orElseThrow();
                        require(!second.replica() && second.range().firstChunk() == 2
                                        && second.range().chunkCount() == 2,
                                        "primary missing range");
                        var h2 = header(sender, manifest, second.relayId(), second.range(), NOW);
                        require(store.begin(manifest, h2, NOW) && store.markCommitting(h2.reservationId(), NOW)
                                        && store.markStored(h2.reservationId()), "second placement");
                        var third = FileShardPlanner
                                        .choose(manifest, empty, store.active(manifest.transferId(), NOW), candidates,
                                                        NOW)
                                        .orElseThrow();
                        require(third.range().firstChunk() == 4 && third.range().chunkCount() == 1 && !third.replica(),
                                        "last chunk primary");
                        var h3 = header(sender, manifest, third.relayId(), third.range(), NOW);
                        require(store.begin(manifest, h3, NOW), "third reservation");
                        require(FileShardPlanner
                                        .choose(manifest, empty, store.active(manifest.transferId(), NOW), candidates,
                                                        NOW)
                                        .isEmpty(), "pending primary counted as stored");
                        require(store.markCommitting(h3.reservationId(), NOW) && store.markStored(h3.reservationId()),
                                        "third commit");

                        var replica = FileShardPlanner
                                        .choose(manifest, empty, store.active(manifest.transferId(), NOW), candidates,
                                                        NOW)
                                        .orElseThrow();
                        require(replica.replica() && replica.range().firstChunk() == 0
                                        && !replica.relayId().equals(h1.relayId()),
                                        "replica placement");
                        require(!store.begin(manifest, header(sender, manifest, h1.relayId(), replica.range(), NOW),
                                        NOW),
                                        "same relay replica");
                        var h4 = header(sender, manifest, replica.relayId(), replica.range(), NOW);
                        require(store.begin(manifest, h4, NOW), "second copy");
                        require(!store.begin(manifest,
                                        header(sender, manifest, relayA.nodeId(),
                                                        new FileShardHeader.Range(manifest.size(), 0, 1), NOW),
                                        NOW), "third copy");
                        require(store.markCommitting(h4.reservationId(), NOW), "ambiguous commit persisted");
                        var restarted = new FileShardPlacementStorage(db);
                        require(restarted.find(h4.reservationId()).orElseThrow()
                                        .state() == FileShardPlacementStorage.State.COMMITTING, "lost commit state");
                        require(restarted.active(manifest.transferId(), NOW + DAY).size() == 4,
                                        "premature release under clock skew");
                        require(restarted
                                        .active(manifest.transferId(),
                                                        NOW + DAY + FileShardPlacementStorage.CLOCK_MARGIN)
                                        .isEmpty(), "lease not released");
                        require(restarted.find(h4.reservationId()).isPresent(), "late receipt history lost");
                        long repairAt = NOW + DAY + FileShardPlacementStorage.CLOCK_MARGIN;
                        var repair = FileShardPlanner
                                        .choose(manifest, empty, restarted.active(manifest.transferId(), repairAt),
                                                        candidates, repairAt)
                                        .orElseThrow();
                        require(!repair.replica() && repair.range().firstChunk() == 0,
                                        "expired placement blocks repair");

                        try (var connection = db.getConnection();
                                        var update = connection.prepareStatement(
                                                        "UPDATE file_offers SET next_chunk=1,source_paused=1 WHERE transfer_id=?");
                                        var insert = connection.prepareStatement(
                                                        "INSERT INTO file_chunk_confirmations(transfer_id,chunk_index) VALUES(?,?)")) {
                                update.setString(1, manifest.transferId());
                                update.executeUpdate();
                                insert.setString(1, manifest.transferId());
                                insert.setInt(2, 3);
                                insert.executeUpdate();
                        }
                        var confirmed = restarted.confirmed(manifest);
                        require(confirmed.cardinality() == 2 && confirmed.get(0) && confirmed.get(3),
                                        "selective progress union");
                        long later = NOW + DAY + FileShardPlacementStorage.CLOCK_MARGIN;
                        var fresh = header(sender, manifest, relayC.nodeId(),
                                        new FileShardHeader.Range(manifest.size(), 1, 1),
                                        later);
                        require(!restarted.begin(manifest, fresh, later), "paused placement");
                        require(restarted.cleanup(NOW + DAY + FileShardPlacementStorage.CLOCK_MARGIN
                                        + FileShardPlacementStorage.RECEIPT_HISTORY) == 4, "history expiry");
                        require(restarted.find(h4.reservationId()).isEmpty(), "expired history retained");
                } finally {
                        try (var paths = Files.walk(dir)) {
                                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(path);
                        }
                }
                System.out.println("Sencentra durable offline file placement and quota planning checks passed");
        }

        private static FileShardPlanner.Candidate candidate(NodeIdentity relay, long bytes, int slots, long lease) {
                return new FileShardPlanner.Candidate(relay.nodeId(),
                                new StorageCapacityPayload(bytes, bytes, slots, lease, new byte[64]));
        }

        private static FileShardHeader header(NodeIdentity sender, FileManifest manifest, String relay,
                        FileShardHeader.Range range, long now) throws Exception {
                return FileShardHeader.create(sender, manifest, id(), relay, range, now, now + DAY, new byte[32]);
        }

        private static NodeIdentity identity() throws Exception {
                var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                return new NodeIdentity(
                                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                                                .digest(key.getPublic().getEncoded())),
                                key);
        }

        private static String id() {
                return UUID.randomUUID().toString();
        }

        private static void require(boolean value, String reason) {
                if (!value)
                        throw new AssertionError(reason);
        }
}
