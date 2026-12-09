package io.github.q7nm.sencentra.storage.messaging;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.offline.OfflinePlacementStorage;

@Tag("component")
@Tag("conversations")
@Timeout(180)
final class ReplayStorageTest {

    private static final String LOCAL = "a".repeat(64);
    private static final String PEER = "b".repeat(64);
    private static final String OTHER = "c".repeat(64);

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static Message incoming(String id, String peer, long now, boolean control) {
        return new Message(id, peer, LOCAL, new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", !control, control);
    }

    private static int pendingCount(DatabaseManager database) throws SQLException {
        try (var connection = database.getConnection();
                var query = connection.createStatement();
                var rows = query.executeQuery("SELECT COUNT(*) FROM pending_message_deletions")) {
            assertTrue(rows.next(), "Missing pending deletion count");
            return rows.getInt(1);
        }
    }

    private static void rejectDeletion(MessageStorage storage, Message deletion, String target) throws SQLException {
        try {
            storage.importDeletion(deletion, target);
            throw new AssertionError("Pending deletion quota exceeded");
        } catch (SQLException expected) {
            assertTrue("Pending deletion limit reached".equals(expected.getMessage()), "Unexpected quota failure");
        }
        assertTrue(storage.findMessageById(deletion.messageId()).isEmpty(), "Rejected control was committed");
    }

    private static void checkPendingDeletions(Path path, long now) throws Exception {
        var database = new DatabaseManager(path);
        database.initializeRuntime();
        var storage = new MessageStorage(database);
        String target = id();
        Message deletion = incoming(id(), PEER, now, true);
        assertTrue(storage.importDeletion(deletion, target), "Early deletion rejected");
        assertTrue(!storage.importDeletion(deletion, target), "Duplicate control inserted");
        for (int i = 1; i < MessageStorageLimits.MAX_PENDING_DELETIONS_PER_PEER; i++)
            assertTrue(storage.importDeletion(incoming(id(), PEER, now, true), id()),
                    "Early deletion rejected before limit");
        assertTrue(pendingCount(database) == MessageStorageLimits.MAX_PENDING_DELETIONS_PER_PEER,
                "Peer quota count changed");
        String overflowTarget = id();
        Message overflow = incoming(id(), PEER, now, true);
        rejectDeletion(storage, overflow, overflowTarget);
        Message repeated = incoming(id(), PEER, now, true);
        assertTrue(storage.importDeletion(repeated, target), "Existing marker rejected at limit");
        assertTrue(storage.findMessageById(repeated.messageId()).isPresent(), "Repeated control not persisted");
        assertTrue(pendingCount(database) == MessageStorageLimits.MAX_PENDING_DELETIONS_PER_PEER,
                "Repeated deletion consumed another marker");

        var reopened = new DatabaseManager(path);
        reopened.initializeRuntime();
        var restored = new MessageStorage(reopened);
        Message late = incoming(target, PEER, now + 1, false);
        assertTrue(!restored.importVisibleMessage(late), "Late original displayed after reopening");
        assertTrue(!restored.importVisibleMessage(late), "Repeated original displayed");
        var marker = restored.findMessageById(target).orElseThrow();
        assertTrue(marker.deleted() && marker.localPayload() == null && marker.encryptedPayload().length == 0
                && !marker.unread(), "Deletion marker did not replace pending deletion");
        assertTrue(pendingCount(reopened) == MessageStorageLimits.MAX_PENDING_DELETIONS_PER_PEER - 1,
                "Consumed marker did not free quota");
        assertTrue(restored.importDeletion(overflow, overflowTarget), "Rolled-back control could not be retried");
        Message lateEdit = incoming(id(), PEER, now + 2, true);
        assertTrue(restored.importEdit(lateEdit, target, 99, new byte[] { 3 }), "Late edit not acknowledged");
        assertTrue(restored.findMessageById(lateEdit.messageId()).orElseThrow().deleted()
                && restored.findEdit(target).isEmpty(), "Late edit restored deleted message");
        assertTrue(!restored.markDelivered(target), "Delivery acknowledgement changed deleted state");
        assertTrue(restored.findHistoryRows(LOCAL, PEER, 10, 0).isEmpty(), "Tombstone visible in history");

        try (var connection = reopened.getConnection(); var insert = connection.prepareStatement("""
                INSERT INTO pending_message_deletions(message_id,source_id,destination_id) VALUES(?,?,?)
                """)) {
            connection.setAutoCommit(false);
            int remaining = MessageStorageLimits.MAX_PENDING_DELETIONS - pendingCount(reopened);
            for (int i = 0; i < remaining; i++) {
                insert.setString(1, id());
                insert.setString(2, "%064x".formatted(i / MessageStorageLimits.MAX_PENDING_DELETIONS_PER_PEER + 1));
                insert.setString(3, LOCAL);
                insert.addBatch();
            }
            insert.executeBatch();
            connection.commit();
        }
        assertTrue(pendingCount(reopened) == MessageStorageLimits.MAX_PENDING_DELETIONS,
                "Global quota fixture changed");
        rejectDeletion(restored, incoming(id(), OTHER, now, true), id());
        assertTrue(pendingCount(reopened) == MessageStorageLimits.MAX_PENDING_DELETIONS,
                "Global rejection removed a marker");
    }

    private static void checkOutgoingReceipts(Path path, long now) throws Exception {
        var database = new DatabaseManager(path);
        database.initializeRuntime();
        var storage = new MessageStorage(database);
        var placements = new OfflinePlacementStorage(database);
        String messageId = id(), reservationId = id();
        storage.saveMessage(
                new Message(messageId, LOCAL, PEER, new byte[] { 1 }, new byte[] { 2 }, now, "SENT", false, false));
        assertTrue(placements.begin(messageId, LOCAL, PEER, OTHER, reservationId, now, now + 60_000),
                "Placement rejected");
        assertTrue(placements.transition(messageId, reservationId, OfflinePlacementStorage.State.UPLOADING,
                OfflinePlacementStorage.State.COMMITTING, now + 60_000), "Commit history missing");
        assertTrue(!storage.markOfflineDelivered(messageId, LOCAL, PEER, PEER, reservationId),
                "Foreign relay acknowledgement accepted");
        assertTrue(storage.markOfflineDelivered(messageId, LOCAL, PEER, OTHER, reservationId),
                "Matching offline receipt rejected");
        assertTrue(!storage.markOfflineDelivered(messageId, LOCAL, PEER, OTHER, reservationId),
                "Duplicate offline receipt changed status");
        Message read = incoming(id(), PEER, now, true);
        assertTrue(storage.importReadReceipt(read, messageId), "Read receipt rejected");
        assertTrue(!storage.importReadReceipt(read, messageId), "Duplicate read receipt inserted");
        assertTrue("READ".equals(storage.findMessageById(messageId).orElseThrow().status()), "Read status missing");
        assertTrue(!storage.markDelivered(messageId), "Late delivery downgraded read status");
        assertTrue(!storage.markOfflineDelivered(messageId, LOCAL, PEER, OTHER, reservationId),
                "Late offline receipt downgraded read status");
        assertTrue(storage.deleteLocal(LOCAL, PEER, messageId, null), "Outgoing deletion failed");
        assertTrue(storage.importReadReceipt(incoming(id(), PEER, now + 1, true), messageId), "Late read not recorded");
        assertTrue(!storage.markDelivered(messageId), "Late delivery restored deleted state");
        assertTrue(!storage.markOfflineDelivered(messageId, LOCAL, PEER, OTHER, reservationId),
                "Late offline receipt restored deleted state despite matching placement");
        assertTrue(storage.findMessageById(messageId).orElseThrow().deleted(), "Late read restored deleted state");
    }

    private static void checkFileCancellation(Path path, long now) throws Exception {
        var database = new DatabaseManager(path);
        database.initializeRuntime();
        var storage = new MessageStorage(database);
        String transfer = id();
        Message cancel = incoming(id(), PEER, now, true);
        assertTrue(storage.recordFileLifecycle(cancel, transfer, FileControl.Type.CANCEL, 1), "Early cancel rejected");
        assertTrue(!storage.recordFileLifecycle(cancel, transfer, FileControl.Type.CANCEL, 1),
                "Duplicate cancel inserted");
        Message offer = incoming(transfer, PEER, now + 1, true);
        assertTrue(storage.recordFileOffer(offer, now, new byte[] { 3 }), "Cancelled offer not recorded");
        assertTrue(storage.findFileOffer(transfer).orElseThrow().state() == FileOffer.State.CANCELLED,
                "Early cancel did not prevent active offer");
        assertTrue(storage.findMessageById(transfer).orElseThrow().localPayload() == null,
                "Cancelled offer retained key");
        storage.pruneTerminalFileOffers(LOCAL, now + MessageStorage.FILE_TERMINAL_TTL + 2);
        assertTrue(storage.findFileOffer(transfer).isEmpty(), "Terminal offer not pruned");
        assertTrue(!storage.recordFileOffer(offer, now, new byte[] { 3 }), "Pruned offer replay accepted");
        assertTrue(storage.findFileOffer(transfer).isEmpty(), "Pruned transfer reactivated");

        String expired = id();
        assertTrue(storage.recordFileLifecycle(incoming(id(), PEER, now, true), expired, FileControl.Type.CANCEL, 1),
                "Second early cancel rejected");
        long later = now + MessageStorage.FILE_OFFER_TTL + TimeUnit.DAYS.toMillis(2);
        storage.retireTerminalAttachmentKeys(LOCAL, later);
        assertTrue(storage.recordFileOffer(incoming(expired, PEER, later, true), now, new byte[] { 4 }),
                "Expired offer not recorded");
        assertTrue(storage.findFileOffer(expired).isEmpty(), "Expired offer became active after marker expiry");
        assertTrue(storage.findMessageById(expired).orElseThrow().localPayload() == null, "Expired offer retained key");
    }

    @Test
    void pendingDeletionsAreReplaySafeAndBounded(@TempDir Path root) throws Exception {
        checkPendingDeletions(root.resolve("messages.db"), System.currentTimeMillis());
    }

    @Test
    void cancelledAndExpiredOffersCannotBeReactivated(@TempDir Path root) throws Exception {
        checkFileCancellation(root.resolve("files.db"), System.currentTimeMillis());
    }

    @Test
    void deliveryReceiptsAreScopedAndIdempotent(@TempDir Path root) throws Exception {
        checkOutgoingReceipts(root.resolve("receipts.db"), System.currentTimeMillis());
    }
}
