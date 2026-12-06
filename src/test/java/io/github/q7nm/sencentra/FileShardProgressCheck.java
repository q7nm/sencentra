package io.github.q7nm.sencentra;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.crypto.FileProof;
import io.github.q7nm.sencentra.files.offline.FileShardHeader;
import io.github.q7nm.sencentra.files.offline.FileShardReceipt;
import io.github.q7nm.sencentra.files.offline.FileShardPlacementStorage;
import io.github.q7nm.sencentra.files.storage.FileProgressStorage;
import io.github.q7nm.sencentra.messaging.model.FileAttachment;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

import java.io.IOException;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.UUID;

public final class FileShardProgressCheck {

        public static void main(String[] args) throws Exception {
                var sender = identity();
                var recipient = identity();
                var relay = identity();
                long now = System.currentTimeMillis();
                var manifest = new FileManifest(id(), sender.nodeId(), recipient.nodeId(), now,
                                "sample.bin", "application/octet-stream", 3L * FileManifest.CHUNK_BYTES + 1,
                                "a".repeat(64));
                byte[] key = new byte[32];
                new SecureRandom().nextBytes(key);
                byte[] proof = FileProof.create(manifest, key, true, -1);
                try (var control = FileControl.completion(manifest.transferId(), proof);
                                var decoded = FileControl.decode(control.encode())) {
                        require(control.encode().length == 52 && decoded.type() == FileControl.Type.COMPLETE,
                                        "completion encoding");
                        require(FileProof.verify(manifest, key, true, -1, decoded.copyProof()), "completion HMAC");
                        require(!FileProof.verify(manifest, key, true, -1, FileProof.create(manifest, key, false, -1)),
                                        "reflected finish proof");
                        byte[] forged = decoded.copyProof();
                        forged[0] ^= 1;
                        require(!FileProof.verify(manifest, key, true, -1, forged), "forged completion");
                        reject(IOException.class, () -> FileControl.decode(Arrays.copyOf(control.encode(), 51)));
                        reject(IOException.class, () -> FileControl.decode(Arrays.copyOf(control.encode(), 53)));
                        reject(IllegalStateException.class, decoded::copyKey);
                } finally {
                        Arrays.fill(key, (byte) 0);
                        Arrays.fill(proof, (byte) 0);
                }
                var root = Files.createTempDirectory("sencentra-shard-progress-");
                try {
                        var db = new DatabaseManager(root.resolve("test.db"));
                        db.initialize();
                        var messages = new MessageStorage(db);
                        var store = new FileShardPlacementStorage(db);
                        var progress = new FileProgressStorage(db);
                        String transfer = manifest.transferId(), a = sender.nodeId(), b = recipient.nodeId();
                        messages.recordFileOffer(message(transfer, a, b, now, true), now, new byte[] { 3 });
                        require(messages.findAttachment(transfer).orElseThrow().confirmedBytes(manifest, true) == 0,
                                        "pending attachment progress");
                        var finalMessage = message(id(), b, a, now, false);
                        reject(SecurityException.class, () -> messages.recordFileCompletion(finalMessage, transfer,
                                        manifest.chunkCount()));
                        require(messages.findMessageById(finalMessage.messageId()).isEmpty(),
                                        "pending completion retained");
                        messages.recordFileDecision(message(id(), b, a, now, false), transfer, true);
                        var h = FileShardHeader.create(sender, manifest, id(), relay.nodeId(),
                                        new FileShardHeader.Range(manifest.size(), 1, 2), now,
                                        now + FileShardHeader.DEFAULT_RETENTION, new byte[32]);
                        require(store.begin(manifest, h, now), "placement");
                        var receipt = FileShardReceipt.create(recipient, h);
                        require(!store.acceptReceipt(a, relay.nodeId(), manifest, receipt, now), "uncommitted receipt");
                        require(store.markCommitting(h.reservationId(), now), "commit intent");
                        reject(GeneralSecurityException.class, () -> store.acceptReceipt(a, b, manifest, receipt, now));
                        var changedHash = new byte[32];
                        changedHash[0] = 1;
                        var wrong = FileShardHeader.create(sender, manifest, h.reservationId(), relay.nodeId(),
                                        h.range(), h.createdAt(), h.expiresAt(), changedHash);
                        reject(GeneralSecurityException.class, () -> store.acceptReceipt(a, relay.nodeId(), manifest,
                                        FileShardReceipt.create(recipient, wrong), now));
                        require(store.acceptReceipt(a, relay.nodeId(), manifest, receipt, now),
                                        "receipt for ambiguous commit");
                        require(!store.acceptReceipt(a, relay.nodeId(), manifest, receipt, now + 1),
                                        "duplicate progress");
                        require(progress.find(transfer).orElseThrow().nextChunk() == 0, "gap skipped");
                        require(store.confirmed(manifest).cardinality() == 2, "selective count");
                        require(progress.confirmedBytes(manifest) == 2L * FileManifest.CHUNK_BYTES,
                                        "selective byte progress");
                        require(messages.findAttachment(transfer).orElseThrow().confirmedBytes(manifest, true) == 2L
                                        * FileManifest.CHUNK_BYTES, "attachment selective progress");
                        require(!progress.find(transfer).orElseThrow().delivered(), "receipt completed file");
                        require(progress.acknowledge(transfer, a, b, 0, manifest.chunkCount()), "live gap ACK");
                        require(progress.find(transfer).orElseThrow().nextChunk() == 3, "merged prefix");
                        require(!progress.acknowledge(transfer, a, b, 1, manifest.chunkCount()),
                                        "late ACK regressed prefix");
                        require(new FileShardPlacementStorage(db).confirmed(manifest).cardinality() == 3,
                                        "restart lost progress");
                        reject(SecurityException.class,
                                        () -> messages.recordFileCompletion(message(id(), a, b, now, false), transfer,
                                                        manifest.chunkCount()));
                        require(messages.recordFileCompletion(finalMessage, transfer, manifest.chunkCount()),
                                        "whole-file completion");
                        require(progress.find(transfer).orElseThrow().delivered()
                                        && progress.find(transfer).orElseThrow().nextChunk() == 4,
                                        "final proof did not complete");
                        require(progress.confirmedBytes(manifest) == manifest.size(), "final byte progress");
                        require(messages.findAttachment(transfer).orElseThrow().confirmedBytes(manifest,
                                        true) == manifest.size(), "attachment final progress");
                        require(!messages.recordFileCompletion(finalMessage, transfer, manifest.chunkCount()),
                                        "completion replay");
                        require(!store.acceptReceipt(a, relay.nodeId(), manifest, receipt, now + 2),
                                        "late receipt updated delivered file");

                        var tailManifest = new FileManifest(id(), a, b, now, "tail.bin", "application/octet-stream",
                                        2L * FileManifest.CHUNK_BYTES + 1, "a".repeat(64));
                        String tailId = tailManifest.transferId();
                        messages.recordFileOffer(message(tailId, a, b, now, true), now, new byte[] { 3 });
                        messages.recordFileDecision(message(id(), b, a, now, false), tailId, true);
                        var tailHeader = FileShardHeader.create(sender, tailManifest, id(), relay.nodeId(),
                                        new FileShardHeader.Range(tailManifest.size(), 2, 1), now,
                                        now + FileShardHeader.DEFAULT_RETENTION, new byte[32]);
                        require(store.begin(tailManifest, tailHeader, now)
                                        && store.markCommitting(tailHeader.reservationId(), now), "tail placement");
                        require(store.acceptReceipt(a, relay.nodeId(), tailManifest,
                                        FileShardReceipt.create(recipient, tailHeader), now), "tail receipt");
                        require(messages.findAttachment(tailId).orElseThrow().confirmedBytes(tailManifest, true) == 1,
                                        "partial final chunk overcount");
                        require(progress.acknowledge(tailId, a, b, 0, tailManifest.chunkCount()), "tail prefix");
                        require(messages.findAttachment(tailId).orElseThrow().confirmedBytes(tailManifest,
                                        true) == FileManifest.CHUNK_BYTES + 1,
                                        "prefix plus short tail progress");
                        var view = new FileAttachment(tailId, "tail.bin", "application/octet-stream",
                                        tailManifest.size(), "ACCEPTED", false, true, false, true, "COMPLETE", 1,
                                        false);
                        require(view.phase() == FileAttachment.Phase.PAUSED
                                        && view.canPause() && !view.canResume() && !view.canExport()
                                        && view.canCancel(), "remote pause capabilities");
                        var zero = new FileAttachment(id(), "empty.bin", "application/octet-stream", 0,
                                        "ACCEPTED", false, false, false, false, "COMPLETE", 0, false);
                        require(zero.phase() == FileAttachment.Phase.VERIFYING
                                        && !zero.canExport(), "zero-byte file not yet delivered");
                        var removed = new FileAttachment(id(), "removed.bin", "application/octet-stream", 1,
                                        "ACCEPTED", true, false, false, false, null, 1, false);
                        require(removed.phase() == FileAttachment.Phase.DELIVERED
                                        && !removed.canRemove() && !removed.canExport(), "retired file capabilities");
                        String cancelled = id();
                        messages.recordFileOffer(message(cancelled, a, b, now, true), now);
                        messages.recordFileDecision(message(id(), b, a, now, false), cancelled, true);
                        messages.recordFileLifecycle(message(id(), a, b, now, true), cancelled, FileControl.Type.CANCEL,
                                        1);
                        require(messages.recordFileCompletion(message(id(), b, a, now, false), cancelled, 1),
                                        "terminal completion not deduplicated");
                        require(!messages.findFileOffer(cancelled).orElseThrow().delivered(), "terminal state revived");

                        String incoming = id();
                        messages.recordFileOffer(message(incoming, b, a, now, false), now);
                        messages.recordFileDecision(message(id(), a, b, now, true), incoming, true);
                        var outgoing = message(id(), a, b, now, true);
                        require(!messages.recordFileCompletion(outgoing, incoming, 0), "completion without spool");
                        require(messages.findMessageById(outgoing.messageId()).isEmpty(),
                                        "premature completion queued");
                } finally {
                        try (var paths = Files.walk(root)) {
                                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(path);
                        }
                }
                System.out.println("Sencentra mixed file progress and authenticated final completion checks passed");
                System.out.println(
                                "Sencentra attachment view, exact selective bytes and action capability checks passed");
        }

        private static Message message(String id, String source, String destination, long now, boolean outgoing) {
                return new Message(id, source, destination, outgoing ? new byte[0] : new byte[] { 1 },
                                new byte[] { 2 }, now, outgoing ? "QUEUED" : "RECEIVED", false, true);
        }

        private static NodeIdentity identity() throws Exception {
                var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                return new NodeIdentity(HexFormat.of().formatHex(
                                MessageDigest.getInstance("SHA-256").digest(pair.getPublic().getEncoded())), pair);
        }

        private static String id() {
                return UUID.randomUUID().toString();
        }

        private static void require(boolean value, String reason) {
                if (!value)
                        throw new AssertionError(reason);
        }

        private static void reject(Class<? extends Exception> type, Action action) throws Exception {
                try {
                        action.run();
                } catch (Exception e) {
                        if (type.isInstance(e))
                                return;
                        throw e;
                }
                throw new AssertionError("Expected " + type.getSimpleName());
        }

        @FunctionalInterface
        private interface Action {

                void run() throws Exception;
        }
}
