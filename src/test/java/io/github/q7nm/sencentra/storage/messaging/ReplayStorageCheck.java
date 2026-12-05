package io.github.q7nm.sencentra.storage.messaging;

import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.offline.OfflinePlacementStorage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class ReplayStorageCheck {
    private static final String LOCAL = "a".repeat(64);
    private static final String PEER = "b".repeat(64);
    private static final String OTHER = "c".repeat(64);

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static Message incoming(String id, String peer, long now, boolean control) {
        return new Message(id, peer, LOCAL, new byte[] { 1 }, new byte[] { 2 }, now,
                "RECEIVED", !control, control);
    }

    private static int pendingCount(DatabaseManager database) throws SQLException {
        try (var connection = database.getConnection();
                var query = connection.createStatement();
                var rows = query.executeQuery("SELECT COUNT(*) FROM pending_message_deletions")) {
            check(rows.next(), "Missing pending deletion count");
            return rows.getInt(1);
        }
    }

    private static void rejectDeletion(MessageStorage storage, Message deletion, String target) throws SQLException {
        try {
            storage.importDeletion(deletion, target);
            throw new AssertionError("Pending deletion quota exceeded");
        } catch (SQLException expected) {
            check("Pending deletion limit reached".equals(expected.getMessage()), "Unexpected quota failure");
        }
        check(storage.findMessageById(deletion.messageId()).isEmpty(), "Rejected control was committed");
    }

    private static void checkPendingDeletions(Path path, long now) throws Exception {
        var database = new DatabaseManager(path);
        database.initializeRuntime();
        var storage = new MessageStorage(database);
        String target = id();
        Message deletion = incoming(id(), PEER, now, true);
        check(storage.importDeletion(deletion, target), "Early deletion rejected");
        check(!storage.importDeletion(deletion, target), "Duplicate control inserted");
        for (int i = 1; i < MessageStorage.MAX_PENDING_DELETIONS_PER_PEER; i++)
            check(storage.importDeletion(incoming(id(), PEER, now, true), id()),
                    "Early deletion rejected before limit");
        check(pendingCount(database) == MessageStorage.MAX_PENDING_DELETIONS_PER_PEER, "Peer quota count changed");
        String overflowTarget = id();
        Message overflow = incoming(id(), PEER, now, true);
        rejectDeletion(storage, overflow, overflowTarget);
        Message repeated = incoming(id(), PEER, now, true);
        check(storage.importDeletion(repeated, target), "Existing marker rejected at limit");
        check(storage.findMessageById(repeated.messageId()).isPresent(), "Repeated control not persisted");
        check(pendingCount(database) == MessageStorage.MAX_PENDING_DELETIONS_PER_PEER,
                "Repeated deletion consumed another marker");

        var reopened = new DatabaseManager(path);
        reopened.initializeRuntime();
        var restored = new MessageStorage(reopened);
        Message late = incoming(target, PEER, now + 1, false);
        check(!restored.importVisibleMessage(late), "Late original displayed after reopening");
        check(!restored.importVisibleMessage(late), "Repeated original displayed");
        var marker = restored.findMessageById(target).orElseThrow();
        check(marker.deleted() && marker.localPayload() == null && marker.encryptedPayload().length == 0
                && !marker.unread(), "Deletion marker did not replace pending deletion");
        check(pendingCount(reopened) == MessageStorage.MAX_PENDING_DELETIONS_PER_PEER - 1,
                "Consumed marker did not free quota");
        check(restored.importDeletion(overflow, overflowTarget), "Rolled-back control could not be retried");
        Message lateEdit = incoming(id(), PEER, now + 2, true);
        check(restored.importEdit(lateEdit, target, 99, new byte[] { 3 }), "Late edit not acknowledged");
        check(restored.findMessageById(lateEdit.messageId()).orElseThrow().deleted()
                && restored.findEdit(target).isEmpty(), "Late edit restored deleted message");
        check(!restored.markDelivered(target), "Delivery acknowledgement changed deleted state");
        check(restored.findMessagesWithPeer(LOCAL, PEER, 10, 0).isEmpty(), "Tombstone visible in history");

        // Seed the remaining slots in one transaction; exercise admission via the real
        // import API.
        try (var connection = reopened.getConnection(); var insert = connection.prepareStatement("""
                INSERT INTO pending_message_deletions(message_id,source_id,destination_id) VALUES(?,?,?)
                """)) {
            connection.setAutoCommit(false);
            int remaining = MessageStorage.MAX_PENDING_DELETIONS - pendingCount(reopened);
            for (int i = 0; i < remaining; i++) {
                insert.setString(1, id());
                insert.setString(2, "%064x".formatted(i / MessageStorage.MAX_PENDING_DELETIONS_PER_PEER + 1));
                insert.setString(3, LOCAL);
                insert.addBatch();
            }
            insert.executeBatch();
            connection.commit();
        }
        check(pendingCount(reopened) == MessageStorage.MAX_PENDING_DELETIONS, "Global quota fixture changed");
        rejectDeletion(restored, incoming(id(), OTHER, now, true), id());
        check(pendingCount(reopened) == MessageStorage.MAX_PENDING_DELETIONS, "Global rejection removed a marker");
    }

    private static void checkOutgoingReceipts(Path path, long now) throws Exception {
        var database = new DatabaseManager(path);
        database.initializeRuntime();
        var storage = new MessageStorage(database);
        var placements = new OfflinePlacementStorage(database);
        String messageId = id(), reservationId = id();
        storage.saveMessage(new Message(messageId, LOCAL, PEER, new byte[] { 1 }, new byte[] { 2 }, now,
                "SENT", false, false));
        check(placements.begin(messageId, LOCAL, PEER, OTHER, reservationId, now, now + 60_000),
                "Placement rejected");
        check(placements.transition(messageId, reservationId, OfflinePlacementStorage.State.UPLOADING,
                OfflinePlacementStorage.State.COMMITTING, now + 60_000), "Commit history missing");
        check(!storage.markOfflineDelivered(messageId, LOCAL, PEER, PEER, reservationId),
                "Foreign relay acknowledgement accepted");
        check(storage.markOfflineDelivered(messageId, LOCAL, PEER, OTHER, reservationId),
                "Matching offline receipt rejected");
        check(!storage.markOfflineDelivered(messageId, LOCAL, PEER, OTHER, reservationId),
                "Duplicate offline receipt changed status");
        Message read = incoming(id(), PEER, now, true);
        check(storage.importReadReceipt(read, messageId), "Read receipt rejected");
        check(!storage.importReadReceipt(read, messageId), "Duplicate read receipt inserted");
        check("READ".equals(storage.findMessageById(messageId).orElseThrow().status()), "Read status missing");
        check(!storage.markDelivered(messageId), "Late delivery downgraded read status");
        check(!storage.markOfflineDelivered(messageId, LOCAL, PEER, OTHER, reservationId),
                "Late offline receipt downgraded read status");
        check(storage.deleteLocal(LOCAL, PEER, messageId, null), "Outgoing deletion failed");
        check(storage.importReadReceipt(incoming(id(), PEER, now + 1, true), messageId), "Late read not recorded");
        check(!storage.markDelivered(messageId), "Late delivery restored deleted state");
        check(!storage.markOfflineDelivered(messageId, LOCAL, PEER, OTHER, reservationId),
                "Late offline receipt restored deleted state despite matching placement");
        check(storage.findMessageById(messageId).orElseThrow().deleted(), "Late read restored deleted state");
    }

    private static void checkFileCancellation(Path path, long now) throws Exception {
        var database = new DatabaseManager(path);
        database.initializeRuntime();
        var storage = new MessageStorage(database);
        String transfer = id();
        Message cancel = incoming(id(), PEER, now, true);
        check(storage.recordFileLifecycle(cancel, transfer, FileControl.Type.CANCEL, 1), "Early cancel rejected");
        check(!storage.recordFileLifecycle(cancel, transfer, FileControl.Type.CANCEL, 1), "Duplicate cancel inserted");
        Message offer = incoming(transfer, PEER, now + 1, true);
        check(storage.recordFileOffer(offer, now, new byte[] { 3 }), "Cancelled offer not recorded");
        check(storage.findFileOffer(transfer).orElseThrow().state() == FileOffer.State.CANCELLED,
                "Early cancel did not prevent active offer");
        check(storage.findMessageById(transfer).orElseThrow().localPayload() == null, "Cancelled offer retained key");
        storage.pruneTerminalFileOffers(LOCAL, now + MessageStorage.FILE_TERMINAL_TTL + 2);
        check(storage.findFileOffer(transfer).isEmpty(), "Terminal offer not pruned");
        check(!storage.recordFileOffer(offer, now, new byte[] { 3 }), "Pruned offer replay accepted");
        check(storage.findFileOffer(transfer).isEmpty(), "Pruned transfer reactivated");

        String expired = id();
        check(storage.recordFileLifecycle(incoming(id(), PEER, now, true), expired, FileControl.Type.CANCEL, 1),
                "Second early cancel rejected");
        long later = now + MessageStorage.FILE_OFFER_TTL + TimeUnit.DAYS.toMillis(2);
        storage.retireTerminalAttachmentKeys(LOCAL, later);
        check(storage.recordFileOffer(incoming(expired, PEER, later, true), now, new byte[] { 4 }),
                "Expired offer not recorded");
        check(storage.findFileOffer(expired).isEmpty(), "Expired offer became active after marker expiry");
        check(storage.findMessageById(expired).orElseThrow().localPayload() == null, "Expired offer retained key");
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("sencentra-replay-storage-");
        try {
            long now = System.currentTimeMillis();
            checkPendingDeletions(root.resolve("messages.db"), now);
            checkFileCancellation(root.resolve("files.db"), now);
            checkOutgoingReceipts(root.resolve("receipts.db"), now);
            System.out.println("Sencentra persistent replay and deletion quota checks passed");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.delete(path);
            }
        }
    }
}
