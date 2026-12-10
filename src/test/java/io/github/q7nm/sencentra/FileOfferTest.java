package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.files.storage.FileStoragePolicy;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

@Tag("component")
@Tag("file-offers")
@Timeout(180)
final class FileOfferTest {

    @Test
    void authenticatesOffersAndClearsTerminalKeys(@TempDir Path directory) throws Exception {
        String a = "a".repeat(64);
        String b = "b".repeat(64);
        String c = "c".repeat(64);
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        var manifest = new FileManifest(id, a, b, now, "test.bin", "application/octet-stream", 1, "1".repeat(64));
        byte[] key = FileChunkCipher.generateKey();
        String replyId = UUID.randomUUID().toString();
        var metadata = new FileAttachmentMetadata(manifest, "Пример вложения", replyId);
        try (var offer = FileControl.offer(metadata, key)) {
            byte[] encoded = offer.encode();
            assertTrue(FileControl.matches(encoded), "offer discriminator");
            try (var decoded = FileControl.decode(encoded)) {
                assertTrue(decoded.type() == FileControl.Type.OFFER && manifest.equals(decoded.manifest()),
                        "offer round trip");
                assertTrue(Arrays.equals(key, decoded.copyKey()), "offer key mismatch");
                assertTrue(metadata.equals(decoded.attachment()), "attachment caption/reply round trip");
                assertTrue(metadata.equals(FileAttachmentMetadata.decode(metadata.encode())), "metadata round trip");
                assertThrows(IOException.class, () -> FileAttachmentMetadata
                        .decode(Arrays.copyOf(metadata.encode(), metadata.encode().length + 1)));
                assertThrows(IllegalArgumentException.class,
                        () -> new FileAttachmentMetadata(manifest, "x".repeat(4097), null));
                assertThrows(IllegalArgumentException.class, () -> new FileAttachmentMetadata(manifest, "", id));
                decoded.validateFor(id, a, b);
                assertThrows(SecurityException.class, () -> decoded.validateFor(id, c, b));
                assertThrows(SecurityException.class, () -> decoded.validateFor(UUID.randomUUID().toString(), a, b));
            }
            assertThrows(IOException.class, () -> FileControl.decode(Arrays.copyOf(encoded, 8)));
            Arrays.fill(encoded, (byte) 0);
        } finally {
            Arrays.fill(key, (byte) 0);
        }

        try (var decision = FileControl.decision(id, true); var decoded = FileControl.decode(decision.encode())) {
            assertTrue(decoded.type() == FileControl.Type.ACCEPT && id.equals(decoded.transferId()),
                    "accept round trip");
            assertThrows(SecurityException.class, () -> decoded.validateFor(id, b, a));
            assertThrows(IOException.class, () -> FileControl.decode(Arrays.copyOf(decision.encode(), 21)));
        }
        try (var decision = FileControl.decision(id, false); var decoded = FileControl.decode(decision.encode())) {
            assertTrue(decoded.type() == FileControl.Type.REJECT, "reject round trip");
        }
        var policy = FileStoragePolicy.defaults();
        assertTrue(policy.shouldAutoAccept(manifest, true) && !policy.shouldAutoAccept(manifest, false),
                "saved contacts only");
        var large = new FileManifest(UUID.randomUUID().toString(), a, b, now, "large.bin", "application/octet-stream",
                25 * FileStoragePolicy.MIB + 1, "1".repeat(64));
        assertTrue(!policy.shouldAutoAccept(large, true), "large file automatically accepted");

        try {
            var database = new DatabaseManager(directory.resolve("test.db"));
            database.initialize();
            var messages = new MessageStorage(database);
            var incoming = control(id, a, b, now, false);
            assertTrue(messages.recordFileOffer(incoming, now, new byte[] { 3 }), "offer import failed");
            assertTrue(!messages.recordFileOffer(incoming, now, new byte[] { 4 }), "duplicate offer imported");
            assertTrue(messages.findAttachment(id).orElseThrow().metadata()[0] == 3, "duplicate changed metadata");
            var visible = messages.findMessageById(id).orElseThrow();
            assertTrue(visible.control() && visible.fileOffer() && visible.visible() && visible.unread(),
                    "attachment visibility");
            assertTrue(messages.findConversations(b, 50, 0, false).getFirst().unreadCount() == 1,
                    "attachment unread summary");
            assertTrue(messages.markRead(b, a, List.of(id), true) == 1, "attachment mark read");
            assertTrue(messages.findPendingRead(b).orElseThrow().messageId().equals(id),
                    "attachment read receipt pending");
            assertTrue(messages.queueReadReceipt(id, control(UUID.randomUUID().toString(), b, a, now, true)),
                    "attachment read receipt queue");
            assertTrue(messages.findFileOffer(id).orElseThrow().state() == FileOffer.State.PENDING,
                    "offer not pending");
            var fake = control(UUID.randomUUID().toString(), c, a, now, false);
            assertThrows(SecurityException.class, () -> messages.recordFileDecision(fake, id, true));
            assertTrue(messages.findMessageById(fake.messageId()).isEmpty(), "foreign decision retained");
            var accept = control(UUID.randomUUID().toString(), b, a, now, true);
            assertTrue(messages.recordFileDecision(accept, id, true), "accept failed");
            assertTrue(messages.findFileOffer(id).orElseThrow().state() == FileOffer.State.ACCEPTED,
                    "accept not persisted");
            var reject = control(UUID.randomUUID().toString(), b, a, now, false);
            assertThrows(SecurityException.class, () -> messages.recordFileDecision(reject, id, false));
            assertTrue(messages.findMessageById(reject.messageId()).isEmpty(), "contradicting decision retained");
            var history = messages.findHistoryRows(b, a, 50, 0);
            assertTrue(history.size() == 1 && history.getFirst().message().fileOffer()
                    && !history.getFirst().message().unread(), "file history includes hidden controls");
            assertTrue(messages.findAttachment(id).orElseThrow().state().equals("ACCEPTED"), "attachment state");
            assertTrue(messages.findFileOffers(b, true, 64, 0).isEmpty(), "accepted offer still pending");
            String outgoingId = UUID.randomUUID().toString();
            assertTrue(messages.recordFileOffer(control(outgoingId, b, a, now, true), now, new byte[] { 3 }),
                    "outgoing offer not queued");
            var remoteReject = control(UUID.randomUUID().toString(), a, b, now, false);
            assertTrue(messages.recordFileDecision(remoteReject, outgoingId, false), "remote rejection failed");
            assertTrue(!messages.recordFileDecision(remoteReject, outgoingId, false), "duplicate decision imported");
            assertTrue(messages.findFileOffer(outgoingId).orElseThrow().state() == FileOffer.State.REJECTED,
                    "rejection not persisted");
            try (var connection = database.getConnection();
                    var statement = connection.prepareStatement("DELETE FROM file_offers WHERE transfer_id=?")) {
                statement.setString(1, outgoingId);
                statement.executeUpdate();
            }
            assertTrue(messages.findAttachment(outgoingId).orElseThrow().state().equals("REJECTED"),
                    "archived state lost");
            assertTrue(messages.findHistoryRows(b, a, 50, 0).size() == 2, "attachment lost after pruning");
            var pruned = messages.findHistoryRows(b, a, 50, 0).stream()
                    .filter(row -> row.message().messageId().equals(outgoingId)).findFirst().orElseThrow();
            assertTrue(pruned.attachment().orElseThrow().state().equals("REJECTED"), "Joined pruned attachment state");

            String earlyId = UUID.randomUUID().toString();
            assertTrue(messages.importDeletion(control(UUID.randomUUID().toString(), a, b, now, false), earlyId),
                    "early deletion");
            assertTrue(!messages.recordFileOffer(control(earlyId, a, b, now, false), now, new byte[] { 3 }),
                    "deleted offer revived");
            assertTrue(messages.findMessageById(earlyId).orElseThrow().deleted(), "missing attachment tombstone");
            assertTrue(messages.findAttachment(earlyId).isEmpty() && messages.findFileOffer(earlyId).isEmpty(),
                    "early deletion retained file");
            assertTrue(!messages.recordFileOffer(control(earlyId, a, b, now, false), now, new byte[] { 3 }),
                    "replayed offer revived");
            assertTrue(
                    messages.recordFileDecision(control(UUID.randomUUID().toString(), b, a, now, false), earlyId, true),
                    "late decision not deduplicated");
            assertTrue(messages.findFileOffer(earlyId).isEmpty(), "late decision revived offer");
            assertTrue(messages.importDeletion(control(UUID.randomUUID().toString(), a, b, now, false), id),
                    "known file deletion");
            assertTrue(messages.findMessageById(id).orElseThrow().deleted() && messages.findAttachment(id).isEmpty()
                    && messages.findFileOffer(id).isEmpty(), "file deletion did not erase state");

            String earlyCancel = UUID.randomUUID().toString();
            var cancellation = control(UUID.randomUUID().toString(), a, b, now, false);
            assertTrue(messages.recordFileLifecycle(cancellation, earlyCancel, FileControl.Type.CANCEL, 1),
                    "early cancel not saved");
            assertTrue(!messages.recordFileLifecycle(cancellation, earlyCancel, FileControl.Type.CANCEL, 1),
                    "duplicate early cancel");
            assertTrue(messages.recordFileOffer(control(earlyCancel, a, b, now, false), now, new byte[] { 3 }),
                    "cancelled offer history lost");
            assertTrue(messages.findFileOffer(earlyCancel).orElseThrow().state() == FileOffer.State.CANCELLED,
                    "early cancel ignored");
            assertTrue(messages.findMessageById(earlyCancel).orElseThrow().localPayload() == null,
                    "early cancel retained key");
            assertTrue(messages.findAttachment(earlyCancel).isPresent(), "early cancel erased history");
            assertTrue(messages.recordFileLifecycle(control(UUID.randomUUID().toString(), a, b, now, false),
                    earlyCancel, FileControl.Type.RESUME, 2), "late resume not acknowledged");
            assertTrue(messages.findFileOffer(earlyCancel).orElseThrow().state() == FileOffer.State.CANCELLED,
                    "late resume revived");
            String foreignCancel = UUID.randomUUID().toString();
            messages.recordFileLifecycle(control(UUID.randomUUID().toString(), c, b, now, false), foreignCancel,
                    FileControl.Type.CANCEL, 1);
            assertTrue(messages.recordFileOffer(control(foreignCancel, a, b, now, false), now, new byte[] { 3 }),
                    "foreign cancel blocked offer");
            assertTrue(messages.findFileOffer(foreignCancel).orElseThrow().state() == FileOffer.State.PENDING,
                    "foreign cancel consumed");
            var localCancel = control(UUID.randomUUID().toString(), b, a, now, true);
            assertTrue(messages.recordFileLifecycle(localCancel, foreignCancel, FileControl.Type.CANCEL, 1, true),
                    "atomic local deletion");
            assertTrue(messages.findMessageById(foreignCancel).orElseThrow().deleted()
                    && messages.findAttachment(foreignCancel).isEmpty()
                    && messages.findFileOffer(foreignCancel).isEmpty(), "local delete retained state");
            assertTrue(messages.findMessageById(localCancel.messageId()).orElseThrow().status().equals("QUEUED"),
                    "cancel not durable");
            String outgoingCancel = UUID.randomUUID().toString();
            assertTrue(messages.recordFileOffer(control(outgoingCancel, b, a, now, true), now, new byte[] { 3 }),
                    "outgoing cancel fixture");
            assertTrue(messages.recordFileLifecycle(control(UUID.randomUUID().toString(), b, a, now, true),
                    outgoingCancel, FileControl.Type.CANCEL, 1), "outgoing cancel");
            assertTrue(messages.findMessageById(outgoingCancel).orElseThrow().localPayload() != null,
                    "pending offer key retired early");
            assertTrue(messages.recordTransmission(outgoingCancel, new byte[] { 1 }, now + 60000),
                    "outgoing offer transmission not recorded");
            assertTrue(messages.markDelivered(outgoingCancel), "outgoing offer delivery not recorded");
            assertTrue(messages.retireTerminalAttachmentKeys(b, now) > 0, "terminal key retirement missing");
            assertTrue(
                    messages.findMessageById(outgoingCancel).orElseThrow().localPayload() == null
                            && messages.findAttachment(outgoingCancel).isPresent(),
                    "retirement removed history or retained key");
            String expiredId = UUID.randomUUID().toString();
            assertTrue(messages.recordFileOffer(control(expiredId, a, b, now, false),
                    now - MessageStorage.FILE_OFFER_TTL - 1, new byte[] { 3 }), "expired offer history");
            assertTrue(
                    messages.findMessageById(expiredId).orElseThrow().localPayload() == null
                            && messages.findAttachment(expiredId).orElseThrow().state().equals("EXPIRED"),
                    "expired key retained");
        } finally {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
    }

    private static Message control(String id, String source, String destination, long now, boolean outgoing) {
        return new Message(id, source, destination, outgoing ? new byte[0] : new byte[] { 1 }, new byte[] { 2 }, now,
                outgoing ? "QUEUED" : "RECEIVED", false, true);
    }
}
