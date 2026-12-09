package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.storage.FileProgressStorage;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl.Type;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

@Tag("component")
@Tag("file-lifecycle")
@Timeout(180)
final class FileExpiryTest {

    private static final String A = "a".repeat(64), B = "b".repeat(64), C = "c".repeat(64);
    private static final long NOW = System.currentTimeMillis();
    private static final long WEEK = MessageStorage.FILE_OFFER_TTL, MONTH = MessageStorage.FILE_IDLE_TTL;

    @Test
    void expiresTransfersAndRejectsReplay(@TempDir Path dir) throws Exception {
        checkExpiredMessageModel();
        try {
            var db = new DatabaseManager(dir.resolve("test.db"));
            db.initialize();
            var messages = new MessageStorage(db);
            var progress = new FileProgressStorage(db);
            String stale = id();
            Message old = message(stale, B, A, NOW, false);
            assertTrue(messages.recordFileOffer(old, NOW - WEEK, null), "expired offline offer acknowledged");
            assertTrue(messages.findFileOffer(stale).isEmpty(), "expired offline offer reactivated");
            assertTrue(!messages.recordFileOffer(old, NOW - WEEK, null), "expired offer replay imported");
            assertTrue(messages.recordFileLifecycle(message(id(), B, A, NOW, false), stale, Type.CANCEL, 1),
                    "late control for archived offer");
            assertTrue(messages.findFileOffer(stale).isEmpty(), "archived control revived offer");

            String delayed = id();
            messages.recordFileOffer(message(delayed, A, B, NOW, true), NOW, null);
            messages.recordFileDecision(message(id(), B, A, NOW + WEEK, false), delayed, true);
            assertTrue(messages.findFileOffer(delayed).orElseThrow().state() == FileOffer.State.EXPIRED,
                    "late accept before maintenance revived offer");
            assertTrue(messages.expireFileOffers(A, NOW + WEEK) == 0, "decision already expired offer");
            assertTrue(messages.pruneTerminalFileOffers(A, NOW + WEEK + MONTH) == 1,
                    "late decision marker not retired");

            String early = id();
            Message pause = message(id(), B, A, NOW, false);
            try {
                messages.recordFileLifecycle(pause, early, Type.PAUSE, 1);
                throw new AssertionError("early pause accepted without offer");
            } catch (SQLException expected) {
            }
            assertTrue(messages.findMessageById(pause.messageId()).isEmpty(), "early pause retained");
            Message cancel = message(id(), B, A, NOW, false);
            assertTrue(messages.recordFileLifecycle(cancel, early, Type.CANCEL, 1), "early cancellation not recorded");
            assertTrue(messages.findMessageById(cancel.messageId()).isPresent(), "early cancellation not durable");
            assertTrue(messages.findFileOffer(early).isEmpty(), "early cancellation created a transfer without offer");
            assertTrue(!messages.recordFileLifecycle(cancel, early, Type.CANCEL, 1),
                    "duplicate early cancellation imported");
            try (var connection = db.getConnection();
                    var query = connection.prepareStatement(
                            "SELECT expires_at FROM pending_file_cancels WHERE transfer_id=? AND source_id=? AND destination_id=?")) {
                query.setString(1, early);
                query.setString(2, B);
                query.setString(3, A);
                try (var row = query.executeQuery()) {
                    assertTrue(row.next() && row.getLong(1) > NOW + WEEK,
                            "early cancellation marker missing or expired");
                }
            }
            var restarted = new MessageStorage(db);
            assertTrue(restarted.recordFileOffer(message(early, B, A, NOW, false), NOW, null),
                    "cancelled offer not recorded");
            assertTrue(restarted.findFileOffer(early).orElseThrow().state() == FileOffer.State.CANCELLED,
                    "durable early cancellation lost on offer");
            assertTrue(!restarted.recordFileLifecycle(cancel, early, Type.CANCEL, 1),
                    "late duplicate cancellation imported");
            try (var connection = db.getConnection();
                    var query = connection
                            .prepareStatement("SELECT COUNT(*) FROM pending_file_cancels WHERE transfer_id=?")) {
                query.setString(1, early);
                try (var row = query.executeQuery()) {
                    assertTrue(row.next() && row.getInt(1) == 0, "matched early cancellation marker not consumed");
                }
            }

            var source = dir.resolve("original.bin");
            Files.write(source, new byte[] { 1, 2, 3 });
            try (var vault = new VaultManager(dir.resolve("test.vault"))) {
                vault.create("test-file-expiry-password".toCharArray());
                try (var spool = FileSpool.open(db, A, vault)) {
                    String pending = spool.prepareOutgoing(source, B, "application/octet-stream", FileWorkProgress.NONE)
                            .transferId();
                    messages.recordFileOffer(message(pending, A, B, NOW, true), NOW, null);
                    assertTrue(messages.expireFileOffers(A, NOW + WEEK - 1) == 0, "premature expiry");
                    assertTrue(messages.expireFileOffers(A, NOW + WEEK) == 1, "pending expiry boundary");
                    assertTrue(messages.findFileOffer(pending).orElseThrow().state() == FileOffer.State.EXPIRED,
                            "pending not expired");
                    var expired = messages.findMessageById(pending).orElseThrow();
                    assertTrue(
                            expired.status().equals("EXPIRED") && expired.control()
                                    && expired.encryptedPayload().length == 0 && expired.localPayload().length > 0,
                            "expired unsent offer cannot be read");
                    assertTrue(!messages.reserveAttempt(pending, NOW + WEEK, NOW + WEEK + 1000),
                            "expired offer retry reserved");
                    assertTrue(!messages.recordTransmission(pending, new byte[] { 3 }, NOW + WEEK + 1000),
                            "expired offer retransmitted");
                    assertTrue(!messages.markDelivered(pending), "late message ACK revived expired offer");
                    assertTrue(spool.discardTerminalTransfers() == 1, "expired spool retained");
                    messages.recordFileDecision(message(id(), B, A, NOW + WEEK, false), pending, true);
                    assertTrue(messages.findFileOffer(pending).orElseThrow().state() == FileOffer.State.EXPIRED,
                            "late accept revived expired");
                    assertTrue(messages.pruneTerminalFileOffers(A, NOW + WEEK + MONTH - 1) == 1,
                            "earlier cancelled marker not pruned");
                    assertTrue(messages.findFileOffer(pending).isPresent(), "terminal marker removed early");
                    assertTrue(messages.pruneTerminalFileOffers(A, NOW + WEEK + MONTH) == 1,
                            "terminal marker not pruned");
                    assertTrue(messages.findMessageById(pending).isPresent(), "dedup record removed");
                    messages.recordFileDecision(message(id(), B, A, NOW + WEEK + MONTH, false), pending, true);
                    assertTrue(messages.findFileOffer(pending).isEmpty(), "archived late accept revived");
                    assertTrue(Files.readAllBytes(source).length == 3, "original removed");

                    String active = spool.prepareOutgoing(source, B, "application/octet-stream", FileWorkProgress.NONE)
                            .transferId();
                    messages.recordFileOffer(message(active, A, B, NOW, true), NOW, null);
                    messages.recordFileDecision(message(id(), B, A, NOW, false), active, true);
                    assertTrue(progress.acknowledge(active, A, B, 0, 1), "progress");
                    long latest;
                    try (var connection = db.getConnection();
                            var query = connection
                                    .prepareStatement("SELECT last_progress_at FROM file_offers WHERE transfer_id=?")) {
                        query.setString(1, active);
                        try (var row = query.executeQuery()) {
                            row.next();
                            latest = row.getLong(1);
                        }
                    }
                    assertTrue(latest >= NOW, "ack did not renew progress");
                    assertTrue(messages.expireFileOffers(A, latest + MONTH - 1) == 0, "active expired early");
                    var row = progress.find(active).orElseThrow();
                    assertTrue(progress.reserveAttempt(row, latest + MONTH - 1, latest + MONTH + 1000),
                            "retry reservation");
                    assertTrue(messages.expireFileOffers(A, latest + MONTH) == 1,
                            "retry improperly prolonged lifetime");
                    assertTrue(spool.discardTerminalTransfers() == 1, "inactive spool retained");

                    String complete = spool
                            .prepareOutgoing(source, B, "application/octet-stream", FileWorkProgress.NONE).transferId();
                    messages.recordFileOffer(message(complete, A, B, NOW, true), NOW, null);
                    messages.recordFileDecision(message(id(), B, A, NOW, false), complete, true);
                    assertTrue(
                            progress.acknowledge(complete, A, B, 0, 1) && progress.acknowledge(complete, A, B, -1, 1),
                            "completion");
                    messages.expireFileOffers(A, NOW + 2 * MONTH);
                    assertTrue(progress.find(complete).orElseThrow().delivered(), "completed expired");
                    assertTrue(spool.discardTerminalTransfers() == 0 && spool.snapshot(complete).isPresent(),
                            "completed spool removed");
                }
            }

            try (var connection = db.getConnection()) {
                connection.setAutoCommit(false);
                try (var insert = connection.prepareStatement(
                        """
                                INSERT INTO messages(message_id,source_id,destination_id,encrypted_payload,local_payload,created_at,status,control,file_offer_record)
                                VALUES(?,?,?,X'01',X'02',?,'RECEIVED',1,1)
                                """);
                        var offer = connection.prepareStatement(
                                """
                                        INSERT INTO file_offers(transfer_id,source_id,destination_id,state,created_at,last_progress_at,terminal_at)
                                        VALUES(?,?,?,'REJECTED',?,?,?)
                                        """)) {
                    for (int i = 0; i < 4096; i++) {
                        String id = id();
                        insert.setString(1, id);
                        insert.setString(2, B);
                        insert.setString(3, A);
                        insert.setLong(4, NOW);
                        insert.addBatch();
                        offer.setString(1, id);
                        offer.setString(2, B);
                        offer.setString(3, A);
                        offer.setLong(4, NOW);
                        offer.setLong(5, NOW);
                        offer.setLong(6, NOW);
                        offer.addBatch();
                    }
                    insert.executeBatch();
                    offer.executeBatch();
                }
                connection.commit();
            }
            String orphan = id();
            assertTrue(messages.recordFileLifecycle(message(id(), B, A, NOW, false), orphan, Type.CANCEL, 1),
                    "orphan cancellation not recorded");
            long expires;
            try (var connection = db.getConnection();
                    var query = connection
                            .prepareStatement("SELECT expires_at FROM pending_file_cancels WHERE transfer_id=?")) {
                query.setString(1, orphan);
                try (var row = query.executeQuery()) {
                    assertTrue(row.next(), "orphan marker missing");
                    expires = row.getLong(1);
                }
            }
            messages.retireTerminalAttachmentKeys(A, expires - 1);
            try (var connection = db.getConnection();
                    var query = connection
                            .prepareStatement("SELECT COUNT(*) FROM pending_file_cancels WHERE transfer_id=?")) {
                query.setString(1, orphan);
                try (var row = query.executeQuery()) {
                    assertTrue(row.next() && row.getInt(1) == 1, "early cancellation expired prematurely");
                }
            }
            messages.retireTerminalAttachmentKeys(A, expires);
            try (var connection = db.getConnection();
                    var query = connection
                            .prepareStatement("SELECT COUNT(*) FROM pending_file_cancels WHERE transfer_id=?")) {
                query.setString(1, orphan);
                try (var row = query.executeQuery()) {
                    assertTrue(row.next() && row.getInt(1) == 0, "expired orphan cancellation not removed");
                }
            }
            long attachmentTime = System.currentTimeMillis();
            String visible = id();
            assertTrue(messages.recordFileOffer(message(visible, A, B, attachmentTime, true), attachmentTime,
                    new byte[] { 3 }), "visible expiry fixture");
            assertTrue(messages.expireFileOffers(A, attachmentTime + WEEK) >= 1, "visible offer did not expire");
            messages.retireTerminalAttachmentKeys(A, attachmentTime + WEEK);
            var retired = messages.findMessageById(visible).orElseThrow();
            assertTrue(
                    retired.fileOffer() && retired.visible() && retired.localPayload() == null
                            && retired.encryptedPayload().length == 0 && retired.status().equals("EXPIRED"),
                    "expired attachment key retained");
            assertTrue(messages.findAttachment(visible).orElseThrow().state().equals("EXPIRED"),
                    "expired attachment metadata lost");
            long pruneAt = attachmentTime + WEEK + MONTH;
            for (int page = 0; page < 20 && messages.findFileOffer(visible).isPresent(); page++)
                messages.pruneTerminalFileOffers(A, pruneAt);
            assertTrue(messages.findFileOffer(visible).isEmpty(), "expired visible offer not pruned");
            assertTrue(messages.findAttachment(visible).orElseThrow().state().equals("EXPIRED"),
                    "pruned attachment state lost");
            assertTrue(messages.findMessageById(visible).orElseThrow().visible(), "pruned attachment hidden");
            messages.recordFileDecision(message(id(), B, A, pruneAt, false), visible, true);
            assertTrue(messages.findFileOffer(visible).isEmpty(), "late decision revived pruned visible offer");
            String fresh = id();
            assertTrue(messages.recordFileOffer(message(fresh, B, A, NOW, false), NOW, null),
                    "lifetime cap still blocks offers");
            assertTrue(messages.findFileOffer(fresh).orElseThrow().state() == FileOffer.State.PENDING,
                    "new offer not pending");
            try {
                messages.recordFileLifecycle(message(id(), C, A, NOW, false), stale, Type.CANCEL, 2);
                throw new AssertionError("foreign archived control accepted");
            } catch (SecurityException expected) {
            }
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
    }

    private static void checkExpiredMessageModel() {
        for (byte[] wire : new byte[][] { new byte[0], new byte[] { 1 } }) {
            var expired = new Message(id(), A, B, wire, new byte[] { 2 }, NOW, "EXPIRED", false, true);
            assertTrue(expired.status().equals("EXPIRED") && expired.localPayload().length == 1,
                    "valid expired control");
        }
        rejectInvalidExpired(new byte[0], null, true, false);
        rejectInvalidExpired(new byte[] { 1 }, new byte[0], true, false);
        rejectInvalidExpired(null, new byte[] { 2 }, true, false);
        var restoredText = new Message(id(), A, B, new byte[0], new byte[] { 2 }, NOW, "EXPIRED", false, false);
        assertTrue(
                restoredText.visible() && !restoredText.control() && !restoredText.fileOffer()
                        && restoredText.status().equals("EXPIRED") && restoredText.encryptedPayload().length == 0
                        && restoredText.localPayload().length == 1 && !restoredText.unread(),
                "valid restored expired text");
        rejectInvalidExpired(new byte[] { 1 }, new byte[] { 2 }, false, false);
        rejectInvalidExpired(new byte[0], null, false, false);
        rejectInvalidExpired(new byte[0], new byte[0], false, false);
        rejectInvalidExpired(null, new byte[] { 2 }, false, false);
        rejectInvalidExpired(new byte[0], new byte[] { 2 }, false, true);
        rejectInvalidExpired(new byte[0], new byte[] { 2 }, true, true);
    }

    private static void rejectInvalidExpired(byte[] wire, byte[] local, boolean control, boolean unread) {
        try {
            new Message(id(), A, B, wire, local, NOW, "EXPIRED", unread, control);
            throw new AssertionError("Invalid expired message accepted");
        } catch (IllegalArgumentException expected) {
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static Message message(String id, String source, String destination, long now, boolean outgoing) {
        return new Message(id, source, destination, outgoing ? new byte[0] : new byte[] { 1 }, new byte[] { 2 }, now,
                outgoing ? "QUEUED" : "RECEIVED", false, true);
    }
}
