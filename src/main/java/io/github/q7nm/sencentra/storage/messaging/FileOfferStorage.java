package io.github.q7nm.sencentra.storage.messaging;

import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.FileOfferRow;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

final class FileOfferStorage {

    private final DatabaseManager databaseManager;

    FileOfferStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    boolean recordFileOffer(Message message) throws SQLException {
        return recordFileOffer(message, message.createdAt());
    }

    boolean recordFileOffer(Message message, long manifestCreatedAt) throws SQLException {
        return recordFileOffer(message, manifestCreatedAt, null);
    }

    private boolean consumeEarlyCancel(Connection connection, Message offer, long now) throws SQLException {
        try (var delete = connection.prepareStatement("""
                DELETE FROM pending_file_cancels WHERE transfer_id=? AND source_id=? AND destination_id=?
                    AND expires_at>?
                """)) {
            delete.setString(1, offer.messageId());
            delete.setString(2, offer.sourceId());
            delete.setString(3, offer.destinationId());
            delete.setLong(4, now);
            return delete.executeUpdate() == 1;
        }
    }

    private void rememberEarlyCancel(Connection connection, Message message, String id) throws SQLException {
        long now = System.currentTimeMillis();
        try (var cleanup = connection.prepareStatement("DELETE FROM pending_file_cancels WHERE expires_at<=?")) {
            cleanup.setLong(1, now);
            cleanup.executeUpdate();
        }
        try (var query = connection.prepareStatement("""
                SELECT 1 FROM pending_file_cancels WHERE transfer_id=? AND source_id=? AND destination_id=?
                """)) {
            query.setString(1, id);
            query.setString(2, message.sourceId());
            query.setString(3, message.destinationId());
            try (var row = query.executeQuery()) {
                if (row.next())
                    return;
            }
        }
        try (var insert = connection.prepareStatement("""
                INSERT INTO pending_file_cancels(transfer_id,source_id,destination_id,expires_at)
                SELECT ?,?,?,? WHERE (SELECT COUNT(*) FROM pending_file_cancels)<?
                    AND (SELECT COUNT(*) FROM pending_file_cancels WHERE source_id=?)<?
                """)) {
            insert.setString(1, id);
            insert.setString(2, message.sourceId());
            insert.setString(3, message.destinationId());
            insert.setLong(4, now + MessageStorage.FILE_OFFER_TTL + TimeUnit.DAYS.toMillis(1));
            insert.setInt(5, MessageStorage.MAX_PENDING_DELETIONS);
            insert.setString(6, message.sourceId());
            insert.setInt(7, MessageStorage.MAX_PENDING_DELETIONS_PER_PEER);
            if (insert.executeUpdate() != 1)
                throw new SQLException("Pending file cancellation limit reached");
        }
    }

    boolean recordFileOffer(Message message, long manifestCreatedAt, byte[] attachmentMetadata)
            throws SQLException {
        if (attachmentMetadata != null && (attachmentMetadata.length == 0 || attachmentMetadata.length > 8192))
            throw new IllegalArgumentException("Invalid encrypted attachment metadata");
        long now = message.createdAt();
        boolean expired = manifestCreatedAt <= now - MessageStorage.FILE_OFFER_TTL;
        if (manifestCreatedAt <= 0 || manifestCreatedAt > now + TimeUnit.MINUTES.toMillis(5)
                || (expired && "QUEUED".equals(message.status()))) {
            throw new IllegalArgumentException("Invalid file offer lifetime");
        }
        if (!message.control() || !("QUEUED".equals(message.status()) || "RECEIVED".equals(message.status()))) {
            throw new IllegalArgumentException("Invalid file offer message");
        }
        try (var connection = databaseManager.getConnection(); var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                if ("RECEIVED".equals(message.status()) && MessageDeletionStorage.hasPendingDeletion(connection, message.messageId(),
                        message.sourceId(), message.destinationId())) {
                    var marker = new Message(message.messageId(), message.sourceId(), message.destinationId(),
                            new byte[0], null, now, "DELETED", false, true);
                    if (!MessageStorage.saveMessageIfAbsent(connection, marker)) {
                        transaction.execute("ROLLBACK");
                        return false;
                    }
                    try (var mark = connection
                            .prepareStatement("UPDATE messages SET file_offer_record=1 WHERE message_id=?");
                            var remove = connection.prepareStatement("""
                                    DELETE FROM pending_message_deletions
                                    WHERE message_id=? AND source_id=? AND destination_id=?
                                    """)) {
                        mark.setString(1, message.messageId());
                        mark.executeUpdate();
                        remove.setString(1, message.messageId());
                        remove.setString(2, message.sourceId());
                        remove.setString(3, message.destinationId());
                        remove.executeUpdate();
                    }
                    transaction.execute("COMMIT");
                    return false;
                }
                if ("QUEUED".equals(message.status())) {
                    MessageStorage.saveMessage(connection, message);
                } else if (!MessageStorage.saveMessageIfAbsent(connection, message)) {
                    transaction.execute("ROLLBACK");
                    return false;
                }
                boolean cancelled = "RECEIVED".equals(message.status()) && consumeEarlyCancel(connection, message, now);
                try (var mark = connection.prepareStatement("""
                        UPDATE messages SET file_offer_record=1,attachment_metadata=?,attachment_terminal=?,
                            unread=? WHERE message_id=?
                        """)) {
                    mark.setBytes(1, attachmentMetadata);
                    mark.setString(2,
                            attachmentMetadata == null ? null : cancelled ? "CANCELLED" : expired ? "EXPIRED" : null);
                    mark.setInt(3, attachmentMetadata != null && "RECEIVED".equals(message.status()) ? 1 : 0);
                    mark.setString(4, message.messageId());
                    mark.executeUpdate();
                }
                if (attachmentMetadata != null)
                    ConversationStorage.unarchiveOnMessage(connection, message);
                if ((expired || cancelled) && attachmentMetadata != null) {
                    try (var retire = connection.prepareStatement(
                            """
                                    UPDATE messages SET local_payload=NULL,encrypted_payload=X'',next_attempt_at=0 WHERE message_id=?
                                    """)) {
                        retire.setString(1, message.messageId());
                        retire.executeUpdate();
                    }
                }
                if (expired && !cancelled) {
                    transaction.execute("COMMIT");
                    return true;
                }
                if (cancelled) {
                    try (var insert = connection.prepareStatement(
                            """
                                    INSERT INTO file_offers(transfer_id,source_id,destination_id,state,created_at,last_progress_at,terminal_at)
                                    VALUES(?,?,?,'CANCELLED',?,?,?)
                                    """)) {
                        insert.setString(1, message.messageId());
                        insert.setString(2, message.sourceId());
                        insert.setString(3, message.destinationId());
                        insert.setLong(4, Math.min(now, manifestCreatedAt));
                        insert.setLong(5, now);
                        insert.setLong(6, now);
                        insert.executeUpdate();
                    }
                    transaction.execute("COMMIT");
                    return true;
                }
                try (var insert = connection.prepareStatement(
                        """
                                INSERT INTO file_offers(transfer_id,source_id,destination_id,state,created_at,last_progress_at)
                                SELECT ?,?,?,'PENDING',?,?
                                WHERE (SELECT COUNT(*) FROM file_offers WHERE state IN ('PENDING','ACCEPTED') AND delivered=0)<4096
                                  AND (SELECT COUNT(*) FROM file_offers WHERE source_id=? AND destination_id=?
                                       AND state='PENDING')<64
                                """)) {
                    insert.setString(1, message.messageId());
                    insert.setString(2, message.sourceId());
                    insert.setString(3, message.destinationId());
                    insert.setLong(4, Math.min(now, manifestCreatedAt));
                    insert.setLong(5, now);
                    insert.setString(6, message.sourceId());
                    insert.setString(7, message.destinationId());
                    if (insert.executeUpdate() != 1)
                        throw new SQLException("File offer limit reached");
                }
                transaction.execute("COMMIT");
                return true;
            } catch (SQLException | RuntimeException exception) {
                try {
                    transaction.execute("ROLLBACK");
                } catch (SQLException rollback) {
                    exception.addSuppressed(rollback);
                }
                throw exception;
            }
        }
    }

    boolean recordFileDecision(Message decision, String transferId, boolean accepted)
            throws SQLException {
        if (!decision.control() || !("QUEUED".equals(decision.status()) || "RECEIVED".equals(decision.status()))) {
            throw new IllegalArgumentException("Invalid file decision message");
        }
        String state = accepted ? "ACCEPTED" : "REJECTED";
        boolean outgoing = "QUEUED".equals(decision.status());
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (outgoing) {
                    MessageStorage.saveMessage(connection, decision);
                } else if (!MessageStorage.saveMessageIfAbsent(connection, decision)) {
                    connection.rollback();
                    return false;
                }
                try (var expire = connection.prepareStatement("""
                        UPDATE file_offers SET state='EXPIRED',terminal_at=?,next_attempt_at=0
                        WHERE transfer_id=? AND source_id=? AND destination_id=?
                          AND state='PENDING' AND created_at<=?
                        """)) {
                    expire.setLong(1, decision.createdAt());
                    expire.setString(2, transferId);
                    expire.setString(3, decision.destinationId());
                    expire.setString(4, decision.sourceId());
                    expire.setLong(5, decision.createdAt() - MessageStorage.FILE_OFFER_TTL);
                    expire.executeUpdate();
                }
                try (var update = connection.prepareStatement("""
                        UPDATE file_offers SET state=CASE WHEN state IN ('CANCELLED','EXPIRED') THEN state ELSE ? END,
                            last_progress_at=CASE WHEN state='PENDING' THEN ? ELSE last_progress_at END,
                            terminal_at=CASE WHEN state='PENDING' AND ?='REJECTED' THEN ? ELSE terminal_at END
                        WHERE transfer_id=? AND source_id=? AND destination_id=?
                          AND (state='PENDING' OR (state IN (?, 'CANCELLED','EXPIRED') AND ?=0))
                        """)) {
                    update.setString(1, state);
                    update.setLong(2, decision.createdAt());
                    update.setString(3, state);
                    update.setLong(4, decision.createdAt());
                    update.setString(5, transferId);
                    update.setString(6, decision.destinationId());
                    update.setString(7, decision.sourceId());
                    update.setString(8, state);
                    update.setInt(9, outgoing ? 1 : 0);
                    if (update.executeUpdate() != 1
                            && (outgoing || !archivedFileOffer(connection, transferId, decision, true)))
                        throw new SecurityException("File decision does not match pending offer");
                }
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    boolean recordFileLifecycle(Message message, String id,
            FileControl.Type type, long revision) throws SQLException {
        return recordFileLifecycle(message, id, type, revision, false);
    }

    boolean recordFileLifecycle(Message message, String id,
            FileControl.Type type, long revision,
            boolean eraseLocalMessage) throws SQLException {
        if (eraseLocalMessage && (!"QUEUED".equals(message.status())
                || type != FileControl.Type.CANCEL))
            throw new IllegalArgumentException("Invalid local cancellation");
        if (!message.control() || !FileControl.isLifecycle(type)
                || revision <= 0 || !("QUEUED".equals(message.status()) || "RECEIVED".equals(message.status()))) {
            throw new IllegalArgumentException("Invalid file lifecycle message");
        }
        boolean outgoing = "QUEUED".equals(message.status());
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (outgoing)
                    MessageStorage.saveMessage(connection, message);
                else if (!MessageStorage.saveMessageIfAbsent(connection, message)) {
                    connection.rollback();
                    return false;
                }
                FileOfferRow row;
                try (var query = connection.prepareStatement("""
                        SELECT transfer_id,source_id,destination_id,state,source_revision,destination_revision,
                               source_paused,destination_paused,delivered FROM file_offers WHERE transfer_id=?
                        """)) {
                    query.setString(1, id);
                    try (var result = query.executeQuery()) {
                        row = result.next() ? mapFileOffer(result) : null;
                    }
                }
                if (row == null) {
                    if (!outgoing && archivedFileOffer(connection, id, message, false)) {
                        connection.commit();
                        return true;
                    }
                    if (!outgoing && type == FileControl.Type.CANCEL) {
                        try (var query = connection.prepareStatement("SELECT 1 FROM messages WHERE message_id=?")) {
                            query.setString(1, id);
                            try (var known = query.executeQuery()) {
                                if (known.next())
                                    throw new SecurityException("Cancellation target mismatch");
                            }
                        }
                        rememberEarlyCancel(connection, message, id);
                        connection.commit();
                        return true;
                    }
                    throw new SQLException("File offer not yet available");
                }
                boolean source = row.sourceId().equals(message.sourceId())
                        && row.destinationId().equals(message.destinationId());
                boolean destination = row.destinationId().equals(message.sourceId())
                        && row.sourceId().equals(message.destinationId());
                if (!source && !destination)
                    throw new SecurityException("Foreign file lifecycle");
                long previous = source ? row.sourceRevision() : row.destinationRevision();
                boolean cancel = type == FileControl.Type.CANCEL;
                boolean pause = type == FileControl.Type.PAUSE;
                boolean terminal = row.delivered() || row.state() == FileOffer.State.CANCELLED
                        || row.state() == FileOffer.State.REJECTED
                        || row.state() == FileOffer.State.EXPIRED;
                if (outgoing && (terminal || revision != previous + 1
                        || (!cancel && row.state() != FileOffer.State.ACCEPTED))) {
                    throw new IllegalStateException("File lifecycle no longer applicable");
                }
                if (!terminal && (cancel || revision > previous)) {
                    String column = source ? "source" : "destination";
                    try (var update = connection.prepareStatement("UPDATE file_offers SET " + column
                            + "_revision=?, " + column
                            + "_paused=?, state=CASE WHEN ?=1 THEN 'CANCELLED' ELSE state END,"
                            + " terminal_at=CASE WHEN ?=1 THEN ? ELSE terminal_at END,"
                            + " next_attempt_at=0 WHERE transfer_id=? AND delivered=0 AND state IN ('PENDING','ACCEPTED')")) {
                        update.setLong(1, Math.max(revision, previous));
                        update.setInt(2, pause ? 1 : 0);
                        update.setInt(3, cancel ? 1 : 0);
                        update.setInt(4, cancel ? 1 : 0);
                        update.setLong(5, message.createdAt());
                        update.setString(6, id);
                        if (update.executeUpdate() != 1)
                            throw new SQLException("File lifecycle changed concurrently");
                    }
                }
                if (eraseLocalMessage) {
                    try (var erase = connection.prepareStatement("""
                            UPDATE messages SET status='DELETED',encrypted_payload=X'',local_payload=NULL,
                                next_attempt_at=0,unread=0,read_receipt_pending=0
                            WHERE message_id=? AND file_offer_record=1 AND status<>'DELETED'
                            """)) {
                        erase.setString(1, id);
                        if (erase.executeUpdate() != 1)
                            throw new SQLException("File message changed");
                    }
                    eraseAttachment(connection, id);
                    MessageEditStorage.eraseRelatedEdits(connection, id);
                }
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    boolean recordFileCompletion(Message completion, String id, int chunkCount) throws SQLException {
        boolean outgoing = "QUEUED".equals(completion.status());
        if (!completion.control() || !(outgoing || "RECEIVED".equals(completion.status()))
                || chunkCount < -1 || chunkCount > 4370 || (outgoing && chunkCount < 0))
            throw new IllegalArgumentException("Invalid file completion");
        try (var connection = databaseManager.getConnection(); var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                String state = null;
                boolean delivered = false;
                try (var query = connection.prepareStatement("""
                        SELECT state,delivered FROM file_offers WHERE transfer_id=? AND source_id=? AND destination_id=?
                        """)) {
                    query.setString(1, id);
                    query.setString(2, completion.destinationId());
                    query.setString(3, completion.sourceId());
                    try (var row = query.executeQuery()) {
                        if (row.next()) {
                            state = row.getString(1);
                            delivered = row.getInt(2) != 0;
                        }
                    }
                }
                if (state == null) {
                    if (outgoing || !archivedFileOffer(connection, id, completion, true))
                        throw new SecurityException("Unknown file completion");
                } else if ("PENDING".equals(state)) {
                    throw new SecurityException("File not accepted");
                } else if ("ACCEPTED".equals(state)) {
                    if (chunkCount < 0 && !delivered)
                        throw new SecurityException("Missing file completion proof");
                    if (outgoing) {
                        try (var query = connection.prepareStatement("""
                                SELECT 1 FROM file_spools s JOIN file_offers f ON f.transfer_id=s.transfer_id
                                WHERE s.transfer_id=? AND s.direction='IN' AND s.state='COMPLETE'
                                  AND s.destination_id=? AND s.source_id=?
                                  AND (f.delivered=1 OR (f.source_paused=0 AND f.destination_paused=0))
                                  AND (SELECT COUNT(*) FROM file_spool_chunks c WHERE c.transfer_id=s.transfer_id)=?
                                """)) {
                            query.setString(1, id);
                            query.setString(2, completion.sourceId());
                            query.setString(3, completion.destinationId());
                            query.setInt(4, chunkCount);
                            try (var row = query.executeQuery()) {
                                if (!row.next()) {
                                    transaction.execute("ROLLBACK");
                                    return false;
                                }
                            }
                        }
                    }
                    if (!delivered) {
                        try (var update = connection.prepareStatement("""
                                UPDATE file_offers SET delivered=1,next_chunk=?,next_attempt_at=0,last_progress_at=?
                                WHERE transfer_id=? AND state='ACCEPTED' AND delivered=0
                                """)) {
                            update.setInt(1, chunkCount);
                            update.setLong(2, completion.createdAt());
                            update.setString(3, id);
                            if (update.executeUpdate() != 1)
                                throw new SQLException("File completion state changed");
                        }
                        try (var delete = connection
                                .prepareStatement("DELETE FROM file_chunk_confirmations WHERE transfer_id=?")) {
                            delete.setString(1, id);
                            delete.executeUpdate();
                        }
                    }
                } else if (outgoing) {
                    transaction.execute("ROLLBACK");
                    return false;
                }
                boolean inserted = MessageStorage.saveMessageIfAbsent(connection, completion);
                if (!inserted) {
                    transaction.execute("ROLLBACK");
                    return false;
                }
                transaction.execute("COMMIT");
                return true;
            } catch (SQLException | RuntimeException exception) {
                try {
                    transaction.execute("ROLLBACK");
                } catch (SQLException rollback) {
                    exception.addSuppressed(rollback);
                }
                throw exception;
            }
        }
    }

    private boolean archivedFileOffer(Connection connection, String id, Message control, boolean decision)
            throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT source_id,destination_id FROM messages WHERE message_id=? AND file_offer_record=1
                    AND NOT EXISTS (SELECT 1 FROM file_offers WHERE transfer_id=messages.message_id)
                """)) {
            query.setString(1, id);
            try (var result = query.executeQuery()) {
                if (!result.next())
                    return false;
                String source = result.getString(1), destination = result.getString(2);
                return (source.equals(control.destinationId()) && destination.equals(control.sourceId()))
                        || (!decision && source.equals(control.sourceId())
                                && destination.equals(control.destinationId()));
            }
        }
    }

    int expireFileOffers(String localId, long now) throws SQLException {
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                int count;
                try (var update = connection.prepareStatement("""
                        UPDATE file_offers SET state='EXPIRED',terminal_at=?,next_attempt_at=0
                        WHERE (source_id=? OR destination_id=?) AND delivered=0
                          AND ((state='PENDING' AND created_at<=?)
                            OR (state='ACCEPTED' AND last_progress_at<=?))
                        """)) {
                    update.setLong(1, now);
                    update.setString(2, localId);
                    update.setString(3, localId);
                    update.setLong(4, now - MessageStorage.FILE_OFFER_TTL);
                    update.setLong(5, now - MessageStorage.FILE_IDLE_TTL);
                    count = update.executeUpdate();
                }
                try (var update = connection.prepareStatement("""
                        UPDATE messages SET status='EXPIRED',next_attempt_at=0
                        WHERE source_id=? AND file_offer_record=1 AND status IN ('QUEUED','SENT')
                          AND EXISTS (SELECT 1 FROM file_offers f WHERE f.transfer_id=messages.message_id
                            AND (f.state='EXPIRED' OR (f.state IN ('REJECTED','CANCELLED') AND f.created_at<=?)))
                        """)) {
                    update.setString(1, localId);
                    update.setLong(2, now - MessageStorage.FILE_OFFER_TTL);
                    update.executeUpdate();
                }
                connection.commit();
                return count;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    int retireTerminalAttachmentKeys(String localId, long now) throws SQLException {
        try (var connection = databaseManager.getConnection()) {
            try (var cleanup = connection.prepareStatement("DELETE FROM pending_file_cancels WHERE expires_at<=?")) {
                cleanup.setLong(1, now);
                cleanup.executeUpdate();
            }
            try (var update = connection.prepareStatement("""
                    UPDATE messages SET local_payload=NULL,encrypted_payload=X'',next_attempt_at=0
                    WHERE (source_id=? OR destination_id=?) AND attachment_metadata IS NOT NULL
                        AND local_payload IS NOT NULL AND status IN ('RECEIVED','DELIVERED','READ','EXPIRED')
                        AND (attachment_terminal IN ('REJECTED','CANCELLED','EXPIRED') OR EXISTS (
                            SELECT 1 FROM file_offers f WHERE f.transfer_id=messages.message_id
                                AND f.delivered=0 AND f.state IN ('REJECTED','CANCELLED','EXPIRED')))
                    """)) {
                update.setString(1, localId);
                update.setString(2, localId);
                return update.executeUpdate();
            }
        }
    }

    int pruneTerminalFileOffers(String localId, long now) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var delete = connection.prepareStatement("""
                        DELETE FROM file_offers WHERE transfer_id IN (
                            SELECT f.transfer_id FROM file_offers f JOIN messages m ON m.message_id=f.transfer_id
                            WHERE (f.source_id=? OR f.destination_id=?) AND f.delivered=0
                              AND f.state IN ('REJECTED','CANCELLED','EXPIRED') AND f.terminal_at>0
                              AND f.terminal_at<=?
                              AND NOT EXISTS (SELECT 1 FROM file_spools s WHERE s.transfer_id=f.transfer_id)
                              AND NOT (m.status='QUEUED' OR (m.status='SENT' AND m.next_attempt_at>0))
                            ORDER BY f.terminal_at,f.transfer_id LIMIT 256
                        )
                        """)) {
            delete.setString(1, localId);
            delete.setString(2, localId);
            delete.setLong(3, now - MessageStorage.FILE_TERMINAL_TTL);
            return delete.executeUpdate();
        }
    }

    Optional<FileOfferRow> findFileOffer(String transferId) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var query = connection.prepareStatement(
                        """
                                SELECT transfer_id,source_id,destination_id,state,source_revision,destination_revision,source_paused,destination_paused,delivered
                                FROM file_offers WHERE transfer_id=?
                                """)) {
            query.setString(1, transferId);
            try (var result = query.executeQuery()) {
                return result.next() ? Optional.of(mapFileOffer(result)) : Optional.empty();
            }
        }
    }

    List<FileOfferRow> findFileOffers(String localId, boolean pendingIncoming, int limit, int offset)
            throws SQLException {
        if (limit < 1 || limit > 256 || offset < 0)
            throw new IllegalArgumentException("Invalid file offers page");
        String sql = pendingIncoming
                ? "SELECT transfer_id,source_id,destination_id,state,source_revision,destination_revision,source_paused,destination_paused,delivered FROM file_offers WHERE destination_id=? AND state='PENDING' ORDER BY created_at,transfer_id LIMIT ? OFFSET ?"
                : "SELECT transfer_id,source_id,destination_id,state,source_revision,destination_revision,source_paused,destination_paused,delivered FROM file_offers WHERE (source_id=? OR destination_id=?) ORDER BY created_at DESC,transfer_id LIMIT ? OFFSET ?";
        try (var connection = databaseManager.getConnection(); var query = connection.prepareStatement(sql)) {
            int parameter = 1;
            query.setString(parameter++, localId);
            if (!pendingIncoming)
                query.setString(parameter++, localId);
            query.setInt(parameter++, limit);
            query.setInt(parameter, offset);
            var offers = new ArrayList<FileOfferRow>();
            try (var result = query.executeQuery()) {
                while (result.next())
                    offers.add(mapFileOffer(result));
            }
            return List.copyOf(offers);
        }
    }

    private FileOfferRow mapFileOffer(ResultSet result) throws SQLException {
        return new FileOfferRow(result.getString(1), result.getString(2), result.getString(3),
                FileOffer.State.valueOf(result.getString(4)),
                result.getLong(5), result.getLong(6), result.getInt(7) != 0, result.getInt(8) != 0,
                result.getInt(9) != 0);
    }

    boolean wakeResumedOutgoing(String transferId, String localId, String peerId, long revision)
            throws SQLException {
        try (var connection = databaseManager.getConnection();
                var update = connection.prepareStatement("""
                        UPDATE file_offers SET next_attempt_at=0
                        WHERE transfer_id=? AND source_id=? AND destination_id=?
                            AND state='ACCEPTED' AND delivered=0
                            AND source_revision=? AND source_paused=0 AND destination_paused=0
                            AND next_attempt_at>0
                        """)) {
            update.setString(1, transferId);
            update.setString(2, localId);
            update.setString(3, peerId);
            update.setLong(4, revision);
            return update.executeUpdate() == 1;
        }
    }

    boolean removeDeliveredFileCopy(String localId, String transferId) throws SQLException {
        try (var connection = databaseManager.getConnection(); var delete = connection.prepareStatement("""
                DELETE FROM file_spools WHERE transfer_id=? AND (source_id=? OR destination_id=?)
                    AND EXISTS (SELECT 1 FROM file_offers f JOIN messages m ON m.message_id=f.transfer_id
                        WHERE f.transfer_id=file_spools.transfer_id AND f.delivered=1
                            AND m.attachment_metadata IS NOT NULL AND m.status<>'DELETED')
                """)) {
            delete.setString(1, transferId);
            delete.setString(2, localId);
            delete.setString(3, localId);
            return delete.executeUpdate() == 1;
        }
    }

    static void eraseAttachment(Connection connection, String id) throws SQLException {
        try (var spool = connection.prepareStatement("DELETE FROM file_spools WHERE transfer_id=?");
                var offer = connection.prepareStatement("DELETE FROM file_offers WHERE transfer_id=?");
                var metadata = connection.prepareStatement("""
                        UPDATE messages SET attachment_metadata=NULL,attachment_terminal=NULL WHERE message_id=?
                        """)) {
            spool.setString(1, id);
            spool.executeUpdate();
            offer.setString(1, id);
            offer.executeUpdate();
            metadata.setString(1, id);
            metadata.executeUpdate();
        }
    }

    List<String> activeConversationFiles(String localId, String peer) throws SQLException {
        var ids = new ArrayList<String>();
        try (var c = databaseManager.getConnection(); var q = c.prepareStatement("""
                SELECT f.transfer_id FROM file_offers f JOIN messages m ON m.message_id=f.transfer_id
                WHERE f.delivered=0 AND f.state IN ('PENDING','ACCEPTED') AND m.status<>'DELETED'
                    AND ((f.source_id=? AND f.destination_id=?) OR (f.source_id=? AND f.destination_id=?))
                ORDER BY f.created_at,f.transfer_id
                """)) {
            MessageStorage.bindConversation(q, localId, peer);
            try (var rows = q.executeQuery()) {
                while (rows.next())
                    ids.add(rows.getString(1));
            }
        }
        return List.copyOf(ids);
    }
}
