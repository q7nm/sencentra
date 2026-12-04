package io.github.q7nm.sencentra.storage.messaging;

import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.messaging.model.HistorySearchPage;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.config.NetworkLimits;

import java.io.InterruptedIOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.sqlite.Function;

public class MessageStorage {

    private static final int MAX_PENDING_DELETIONS = 4096;
    private static final int MAX_PENDING_DELETIONS_PER_PEER = 256;
    private final DatabaseManager databaseManager;

    public MessageStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    public void saveMessage(Message message) throws SQLException {
        try (Connection connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                saveMessage(connection, message);
                if (!message.control() && !message.deleted())
                    unarchiveOnMessage(connection, message);
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    public void saveOutgoingAndMarkRead(Message message, boolean receipt) throws SQLException {
        if (message.control() || message.unread() || !"QUEUED".equals(message.status())
                || message.sourceId().equals(message.destinationId()))
            throw new IllegalArgumentException("Expected new outgoing text");
        try (Connection connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                saveMessage(connection, message);
                unarchiveOnMessage(connection, message);
                try (var statement = connection.prepareStatement("""
                        UPDATE messages SET unread=0,read_receipt_pending=?
                        WHERE source_id=? AND destination_id=? AND status='RECEIVED'
                          AND (control=0 OR attachment_metadata IS NOT NULL) AND unread=1
                        """)) {
                    statement.setInt(1, receipt ? 1 : 0);
                    statement.setString(2, message.destinationId());
                    statement.setString(3, message.sourceId());
                    statement.executeUpdate();
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    private void saveMessage(Connection connection, Message message) throws SQLException {
        saveMessage(connection, message, null);
    }

    private void saveMessage(Connection connection, Message message, String dependsOn) throws SQLException {
        String sql = """
                INSERT INTO messages (
                    message_id,
                    source_id,
                    destination_id,
                    encrypted_payload,
                    local_payload,
                    created_at,
                    status,
                    unread,
                    control,
                    depends_on
                )
                SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
                WHERE ? = 0 OR (
                    SELECT COUNT(*) < ?
                       AND COALESCE(SUM(length(local_payload)), 0) + ? <= ?
                    FROM messages
                    WHERE source_id = ?
                      AND (status = 'QUEUED' OR (status = 'SENT' AND next_attempt_at > 0))
                )
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, message.messageId());
            statement.setString(2, message.sourceId());
            statement.setString(3, message.destinationId());
            statement.setBytes(4, message.encryptedPayload());
            statement.setBytes(5, message.localPayload());
            statement.setLong(6, message.createdAt());
            statement.setString(7, message.status());
            statement.setInt(8, message.unread() ? 1 : 0);
            statement.setInt(9, message.control() ? 1 : 0);
            statement.setString(10, dependsOn);
            statement.setInt(11, "QUEUED".equals(message.status()) ? 1 : 0);
            statement.setInt(12, NetworkLimits.MAX_QUEUED_MESSAGES);
            byte[] localPayload = message.localPayload();
            long localBytes = localPayload == null ? 0 : localPayload.length;
            statement.setLong(13, localBytes);
            statement.setLong(14, NetworkLimits.MAX_QUEUED_BYTES);
            statement.setString(15, message.sourceId());

            if (statement.executeUpdate() == 0) {
                throw new SQLException("Outgoing message queue is full");
            }
        }
    }

    public record FileOfferRow(String transferId, String sourceId, String destinationId,
            FileOffer.State state, long sourceRevision, long destinationRevision,
            boolean sourcePaused, boolean destinationPaused, boolean delivered) {
        public boolean paused() {
            return sourcePaused || destinationPaused;
        }
    }

    public static final long FILE_OFFER_TTL = TimeUnit.DAYS.toMillis(7);
    public static final long FILE_IDLE_TTL = TimeUnit.DAYS.toMillis(30);
    public static final long FILE_TERMINAL_TTL = TimeUnit.DAYS.toMillis(30);

    public boolean recordFileOffer(Message message) throws SQLException {
        return recordFileOffer(message, message.createdAt());
    }

    public boolean recordFileOffer(Message message, long manifestCreatedAt) throws SQLException {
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
            insert.setLong(4, now + FILE_OFFER_TTL + TimeUnit.DAYS.toMillis(1));
            insert.setInt(5, MAX_PENDING_DELETIONS);
            insert.setString(6, message.sourceId());
            insert.setInt(7, MAX_PENDING_DELETIONS_PER_PEER);
            if (insert.executeUpdate() != 1)
                throw new SQLException("Pending file cancellation limit reached");
        }
    }

    public boolean recordFileOffer(Message message, long manifestCreatedAt, byte[] attachmentMetadata)
            throws SQLException {
        if (attachmentMetadata != null && (attachmentMetadata.length == 0 || attachmentMetadata.length > 8192))
            throw new IllegalArgumentException("Invalid encrypted attachment metadata");
        long now = message.createdAt();
        boolean expired = manifestCreatedAt <= now - FILE_OFFER_TTL;
        if (manifestCreatedAt <= 0 || manifestCreatedAt > now + TimeUnit.MINUTES.toMillis(5)
                || (expired && "QUEUED".equals(message.status()))) {
            throw new IllegalArgumentException("Invalid file offer lifetime");
        }
        if (!message.control() || !("QUEUED".equals(message.status()) || "RECEIVED".equals(message.status()))) {
            throw new IllegalArgumentException("Invalid file offer message");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if ("RECEIVED".equals(message.status()) && hasPendingDeletion(connection, message.messageId(),
                        message.sourceId(), message.destinationId())) {
                    var marker = new Message(message.messageId(), message.sourceId(), message.destinationId(),
                            new byte[0], null, now, "DELETED", false, true);
                    if (!saveMessageIfAbsent(connection, marker)) {
                        connection.rollback();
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
                    connection.commit();
                    return false;
                }
                if ("QUEUED".equals(message.status())) {
                    saveMessage(connection, message);
                } else if (!saveMessageIfAbsent(connection, message)) {
                    connection.rollback();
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
                    unarchiveOnMessage(connection, message);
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
                    connection.commit();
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
                    connection.commit();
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
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public boolean recordFileDecision(Message decision, String transferId, boolean accepted)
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
                    saveMessage(connection, decision);
                } else if (!saveMessageIfAbsent(connection, decision)) {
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
                    expire.setLong(5, decision.createdAt() - FILE_OFFER_TTL);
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

    public boolean recordFileLifecycle(Message message, String id,
            FileControl.Type type, long revision) throws SQLException {
        return recordFileLifecycle(message, id, type, revision, false);
    }

    public boolean recordFileLifecycle(Message message, String id,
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
                    saveMessage(connection, message);
                else if (!saveMessageIfAbsent(connection, message)) {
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
                    eraseRelatedEdits(connection, id);
                }
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public boolean recordFileCompletion(Message completion, String id, int chunkCount) throws SQLException {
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
                boolean inserted = saveMessageIfAbsent(connection, completion);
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

    public int expireFileOffers(String localId, long now) throws SQLException {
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
                    update.setLong(4, now - FILE_OFFER_TTL);
                    update.setLong(5, now - FILE_IDLE_TTL);
                    count = update.executeUpdate();
                }
                try (var update = connection.prepareStatement("""
                        UPDATE messages SET status='EXPIRED',next_attempt_at=0
                        WHERE source_id=? AND file_offer_record=1 AND status IN ('QUEUED','SENT')
                          AND EXISTS (SELECT 1 FROM file_offers f WHERE f.transfer_id=messages.message_id
                            AND (f.state='EXPIRED' OR (f.state IN ('REJECTED','CANCELLED') AND f.created_at<=?)))
                        """)) {
                    update.setString(1, localId);
                    update.setLong(2, now - FILE_OFFER_TTL);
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

    public int retireTerminalAttachmentKeys(String localId, long now) throws SQLException {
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

    public int pruneTerminalFileOffers(String localId, long now) throws SQLException {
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
            delete.setLong(3, now - FILE_TERMINAL_TTL);
            return delete.executeUpdate();
        }
    }

    public Optional<FileOfferRow> findFileOffer(String transferId) throws SQLException {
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

    public List<FileOfferRow> findFileOffers(String localId, boolean pendingIncoming, int limit, int offset)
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

    public record AttachmentRow(byte[] metadata, String sourceId, String destinationId,
            String state, boolean delivered, boolean sourcePaused, boolean destinationPaused,
            String spoolState, boolean exported, int prefix, int selectiveCount, int selectiveLast,
            long receivedBytes) {
        public AttachmentRow {
            metadata = metadata.clone();
        }

        @Override
        public byte[] metadata() {
            return metadata.clone();
        }

        public boolean paused() {
            return sourcePaused || destinationPaused;
        }

        public long confirmedBytes(FileManifest manifest, boolean outgoing) {
            if (!manifest.sourceId().equals(sourceId) || !manifest.destinationId().equals(destinationId))
                throw new IllegalArgumentException("Invalid attachment participants");
            if (delivered)
                return manifest.size();
            if (!"ACCEPTED".equals(state))
                return 0;
            if (!outgoing) {
                if (receivedBytes < 0 || receivedBytes > manifest.size())
                    throw new IllegalStateException("Invalid received byte count");
                return receivedBytes;
            }
            int chunks = manifest.chunkCount();
            int chunkBytes = FileManifest.CHUNK_BYTES;
            if (prefix < 0 || prefix > chunks || selectiveCount < 0 || selectiveCount > chunks - prefix
                    || (selectiveCount == 0 && selectiveLast != -1)
                    || (selectiveCount > 0 && (selectiveLast < prefix || selectiveLast >= chunks)))
                throw new IllegalStateException("Invalid selective file progress");
            long bytes = Math.min(manifest.size(), (long) prefix * chunkBytes) + (long) selectiveCount * chunkBytes;
            if (selectiveCount > 0 && selectiveLast == chunks - 1)
                bytes -= chunkBytes - manifest.plaintextBytes(selectiveLast);
            if (bytes > manifest.size())
                throw new IllegalStateException("Invalid confirmed byte count");
            return bytes;
        }
    }

    private static final String ATTACHMENT_COLUMNS = """
            m.attachment_metadata AS attachment_metadata,
            COALESCE(f.state,m.attachment_terminal,'EXPIRED') AS attachment_state,
            COALESCE(f.delivered,0) AS attachment_delivered,
            COALESCE(f.source_paused,0) AS attachment_source_paused,
            COALESCE(f.destination_paused,0) AS attachment_destination_paused,
            s.state AS spool_state,s.exported_at IS NOT NULL AS attachment_exported,
            COALESCE(f.next_chunk,0) AS attachment_prefix,
            CASE WHEN f.transfer_id IS NOT NULL THEN (SELECT COUNT(*) FROM file_chunk_confirmations c
                WHERE c.transfer_id=m.message_id AND c.chunk_index>=f.next_chunk) ELSE 0 END AS selective_count,
            CASE WHEN f.transfer_id IS NOT NULL THEN COALESCE((SELECT MAX(c.chunk_index) FROM file_chunk_confirmations c
                WHERE c.transfer_id=m.message_id AND c.chunk_index>=f.next_chunk),-1) ELSE -1 END AS selective_last,
            CASE WHEN s.direction='IN' THEN s.stored_bytes-length(s.sealed_metadata)
                -29*(SELECT COUNT(*) FROM file_spool_chunks c WHERE c.transfer_id=s.transfer_id)
                ELSE 0 END AS received_bytes
            """;

    private static final String ATTACHMENT_JOINS = """
            LEFT JOIN file_offers f ON f.transfer_id=m.message_id AND m.attachment_metadata IS NOT NULL
            LEFT JOIN file_spools s ON s.transfer_id=m.message_id
                AND s.source_id=m.source_id AND s.destination_id=m.destination_id
                AND m.attachment_metadata IS NOT NULL
            """;

    private static final String HISTORY_COLUMNS = """
            m.message_id,m.source_id,m.destination_id,m.encrypted_payload,m.local_payload,
            m.created_at,m.status,m.unread,m.control,(m.attachment_metadata IS NOT NULL) AS file_visible,
            e.revision AS edit_revision,e.local_payload AS edit_payload,
            """ + ATTACHMENT_COLUMNS;

    private static final String HISTORY_JOINS = "LEFT JOIN message_edits e ON e.message_id=m.message_id\n"
            + ATTACHMENT_JOINS;

    public record HistoryRow(Message message, Optional<Edit> edit, Optional<AttachmentRow> attachment) {
    }

    private AttachmentRow mapAttachment(ResultSet row) throws SQLException {
        return new AttachmentRow(row.getBytes("attachment_metadata"), row.getString("source_id"),
                row.getString("destination_id"), row.getString("attachment_state"),
                row.getInt("attachment_delivered") != 0, row.getInt("attachment_source_paused") != 0,
                row.getInt("attachment_destination_paused") != 0, row.getString("spool_state"),
                row.getInt("attachment_exported") != 0, row.getInt("attachment_prefix"),
                row.getInt("selective_count"), row.getInt("selective_last"), row.getLong("received_bytes"));
    }

    private HistoryRow mapHistoryRow(ResultSet row) throws SQLException {
        Message message = mapMessage(row);
        byte[] editPayload = row.getBytes("edit_payload");
        Optional<Edit> edit = editPayload == null ? Optional.empty()
                : Optional.<Edit>of(new Edit(row.getLong("edit_revision"), editPayload));
        Optional<AttachmentRow> attachment = message.fileOffer()
                ? Optional.of(mapAttachment(row))
                : Optional.empty();
        return new HistoryRow(message, edit, attachment);
    }

    public Optional<AttachmentRow> findAttachment(String messageId) throws SQLException {
        String sql = """
                SELECT m.source_id,m.destination_id,%s
                FROM messages m %s
                WHERE m.message_id=? AND m.attachment_metadata IS NOT NULL AND m.status<>'DELETED'
                """.formatted(ATTACHMENT_COLUMNS, ATTACHMENT_JOINS);
        try (var connection = databaseManager.getConnection(); var query = connection.prepareStatement(sql)) {
            query.setString(1, messageId);
            try (var row = query.executeQuery()) {
                return row.next() ? Optional.of(mapAttachment(row)) : Optional.empty();
            }
        }
    }

    public Optional<Message> findMessageById(String messageId)
            throws SQLException {

        String sql = """
                SELECT message_id, source_id, destination_id,
                       encrypted_payload, local_payload, created_at, status, unread, control, (attachment_metadata IS NOT NULL) AS file_visible
                FROM messages
                WHERE message_id = ?
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, messageId);

            try (ResultSet resultSet = statement.executeQuery()) {

                if (resultSet.next()) {
                    return Optional.of(mapMessage(resultSet));
                }

                return Optional.empty();
            }
        }
    }

    public List<Message> findAllMessages(int limit) throws SQLException {

        if (limit < 1) {
            throw new IllegalArgumentException("Limit must be positive");
        }

        String sql = """
                SELECT message_id, source_id, destination_id,
                       encrypted_payload, local_payload, created_at, status, unread, control, (attachment_metadata IS NOT NULL) AS file_visible
                FROM messages WHERE (control=0 OR attachment_metadata IS NOT NULL) AND status<>'DELETED'
                ORDER BY created_at DESC
                LIMIT ?
                """;

        List<Message> messages = new ArrayList<>();

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setInt(1, limit);

            try (ResultSet resultSet = statement.executeQuery()) {

                while (resultSet.next()) {
                    messages.add(mapMessage(resultSet));
                }
            }
        }

        return messages;
    }

    public record SearchRow(String messageId, String sourceId, String destinationId,
            long createdAt, String status, byte[] payload, byte[] attachment,
            long revision, byte[] edit) {
    }

    @FunctionalInterface
    public interface ExportVisitor {
        void accept(SearchRow row) throws Exception;
    }

    public void visitExportRows(String localId, String peerId, ExportVisitor visitor) throws Exception {
        String sql = """
                SELECT m.message_id,m.source_id,m.destination_id,m.created_at,m.status,
                    CASE WHEN m.attachment_metadata IS NULL THEN m.local_payload END,
                    m.attachment_metadata,COALESCE(e.revision,0),e.local_payload
                FROM messages m LEFT JOIN message_edits e ON e.message_id=m.message_id
                WHERE m.status<>'DELETED' AND (m.control=0 OR m.attachment_metadata IS NOT NULL)
                    AND (m.local_payload IS NOT NULL OR m.attachment_metadata IS NOT NULL)
                    AND ((m.source_id=? AND m.destination_id=?) OR (m.source_id=? AND m.destination_id=?))
                ORDER BY m.created_at ASC,m.message_id ASC
                """;
        try (var connection = databaseManager.getConnection();
                var statement = connection.createStatement();
                var query = connection.prepareStatement(sql)) {
            statement.execute("PRAGMA query_only=ON");
            query.setString(1, localId);
            query.setString(2, peerId);
            query.setString(3, peerId);
            query.setString(4, localId);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (Thread.currentThread().isInterrupted())
                        throw new InterruptedIOException("History export interrupted");
                    visitor.accept(new SearchRow(rows.getString(1), rows.getString(2), rows.getString(3),
                            rows.getLong(4), rows.getString(5), rows.getBytes(6), rows.getBytes(7),
                            rows.getLong(8), rows.getBytes(9)));
                }
            }
        }
    }

    public List<SearchRow> findSearchRows(String localId, String peerId,
            HistorySearchPage.Cursor before, int limit)
            throws SQLException {
        if (limit < 1 || limit > 32)
            throw new IllegalArgumentException("Invalid search batch");
        String sql = """
                SELECT m.message_id,m.source_id,m.destination_id,m.created_at,m.status,
                    CASE WHEN m.attachment_metadata IS NULL AND e.message_id IS NULL THEN m.local_payload END,
                    m.attachment_metadata,COALESCE(e.revision,0),e.local_payload
                FROM messages m LEFT JOIN message_edits e ON e.message_id=m.message_id
                WHERE m.status<>'DELETED' AND (m.control=0 OR m.attachment_metadata IS NOT NULL)
                    AND (m.local_payload IS NOT NULL OR m.attachment_metadata IS NOT NULL)
                    AND (m.source_id=? OR m.destination_id=?)
                    AND (? IS NULL OR (m.source_id=? AND m.destination_id=?)
                        OR (m.source_id=? AND m.destination_id=?))
                    AND (? IS NULL OR (m.created_at,m.message_id)<(?,?))
                ORDER BY m.created_at DESC,m.message_id DESC LIMIT ?
                """;
        List<SearchRow> rows = new ArrayList<>();
        try (var connection = databaseManager.getConnection();
                var query = connection.prepareStatement(sql)) {
            query.setString(1, localId);
            query.setString(2, localId);
            query.setString(3, peerId);
            query.setString(4, localId);
            query.setString(5, peerId);
            query.setString(6, peerId);
            query.setString(7, localId);
            query.setString(8, before == null ? null : before.messageId());
            query.setLong(9, before == null ? 0 : before.createdAt());
            query.setString(10, before == null ? null : before.messageId());
            query.setInt(11, limit);
            try (var result = query.executeQuery()) {
                while (result.next())
                    rows.add(new SearchRow(result.getString(1), result.getString(2),
                            result.getString(3), result.getLong(4), result.getString(5), result.getBytes(6),
                            result.getBytes(7), result.getLong(8), result.getBytes(9)));
            }
        }
        return rows;
    }

    public List<Message> findMessagesWithPeer(String localId, String peerId,
            int limit, int offset) throws SQLException {
        return new ArrayList<>(findHistoryRows(localId, peerId, limit, offset).stream()
                .map(row -> Objects.requireNonNull(row).message()).toList());
    }

    public List<Message> findMessagesWithPeerPrefix(String localId, String peerId, int limit) throws SQLException {
        return new ArrayList<>(findHistoryRowsPrefix(localId, peerId, limit).stream()
                .map(row -> Objects.requireNonNull(row).message()).toList());
    }

    public List<HistoryRow> findHistoryRows(String localId, String peerId, int limit, int offset) throws SQLException {
        if (limit < 1 || limit > 500 || offset < 0)
            throw new IllegalArgumentException("Invalid history page");
        return readHistory(localId, peerId, limit, offset);
    }

    public List<HistoryRow> findHistoryRowsPrefix(String localId, String peerId, int limit) throws SQLException {
        if (limit < 1)
            throw new IllegalArgumentException("Invalid history prefix");
        return readHistory(localId, peerId, limit, 0);
    }

    private List<HistoryRow> readHistory(String localId, String peerId, int limit, int offset) throws SQLException {
        try (Connection connection = databaseManager.getConnection()) {
            return readHistory(connection, localId, peerId, limit, offset);
        }
    }

    public record HistorySlice(List<HistoryRow> rows, boolean older, boolean newer, boolean anchorFound) {
        public HistorySlice {
            rows = List.copyOf(rows);
        }
    }

    public HistorySlice findHistoryWindow(String localId, String peerId, int limit, String anchor, String fallback,
            int newerCount)
            throws SQLException {
        if (limit < 1 || limit > 499 || newerCount < 0 || newerCount >= limit)
            throw new IllegalArgumentException("Invalid history window");
        try (Connection connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                OptionalInt rank = anchor == null ? OptionalInt.empty()
                        : historyOffset(connection, localId, peerId, anchor);
                boolean anchorFound = anchor == null || rank.isPresent();
                if (rank.isEmpty() && anchor != null && fallback != null)
                    rank = historyOffset(connection, localId, peerId, fallback);
                int offset = Math.max(0, rank.orElse(0) - newerCount);
                var rows = readHistory(connection, localId, peerId, limit + 1, offset);
                boolean older = rows.size() > limit;
                HistorySlice slice = new HistorySlice(rows.subList(0, Math.min(rows.size(), limit)), older, offset > 0,
                        anchorFound);
                connection.commit();
                return slice;
            } catch (SQLException | RuntimeException failure) {
                connection.rollback();
                throw failure;
            }
        }
    }

    public Optional<HistoryRow> findLatestEditableMessage(String localId, String peerId) throws SQLException {
        String sql = """
                WITH latest AS (
                    SELECT rowid AS sequence FROM messages
                    WHERE source_id=? AND destination_id=? AND status<>'DELETED'
                        AND (control=0 OR attachment_metadata IS NOT NULL)
                        AND (local_payload IS NOT NULL OR attachment_metadata IS NOT NULL)
                    ORDER BY created_at DESC,rowid DESC LIMIT 1
                )
                SELECT %s FROM latest CROSS JOIN messages m ON m.rowid=latest.sequence
                %s
                """.formatted(HISTORY_COLUMNS, HISTORY_JOINS);
        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, localId);
            statement.setString(2, peerId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(mapHistoryRow(result)) : Optional.empty();
            }
        }
    }

    public List<HistoryRow> findHistoryReferences(String localId, String peerId, Set<String> ids) throws SQLException {
        if (ids.isEmpty())
            return List.of();
        if (ids.size() > 499)
            throw new IllegalArgumentException("Too many history references");
        String sql = """
                SELECT %s FROM messages m
                %s
                WHERE m.message_id IN (%s)
                    AND (m.control=0 OR m.attachment_metadata IS NOT NULL)
                    AND (m.local_payload IS NOT NULL OR m.attachment_metadata IS NOT NULL) AND m.status<>'DELETED'
                    AND ((m.source_id=? AND m.destination_id=?) OR (m.source_id=? AND m.destination_id=?))
                """.formatted(HISTORY_COLUMNS, HISTORY_JOINS, String.join(",", Collections.nCopies(ids.size(), "?")));
        List<HistoryRow> rows = new ArrayList<>();
        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            for (String id : ids)
                statement.setString(index++, id);
            statement.setString(index++, localId);
            statement.setString(index++, peerId);
            statement.setString(index++, peerId);
            statement.setString(index, localId);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next())
                    rows.add(mapHistoryRow(result));
            }
        }
        return List.copyOf(rows);
    }

    private List<HistoryRow> readHistory(Connection connection, String localId, String peerId, int limit, int offset)
            throws SQLException {
        String sql = """
                WITH history_page AS (
                    SELECT rowid AS sequence FROM messages
                    WHERE (control=0 OR attachment_metadata IS NOT NULL)
                        AND (local_payload IS NOT NULL OR attachment_metadata IS NOT NULL) AND status<>'DELETED'
                        AND ((source_id=? AND destination_id=?) OR (source_id=? AND destination_id=?))
                    ORDER BY created_at DESC,rowid DESC LIMIT ? OFFSET ?
                )
                SELECT %s FROM history_page page CROSS JOIN messages m ON m.rowid=page.sequence
                %s
                ORDER BY m.created_at DESC,m.rowid DESC
                """.formatted(HISTORY_COLUMNS, HISTORY_JOINS);

        List<HistoryRow> messages = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, localId);
            statement.setString(2, peerId);
            statement.setString(3, peerId);
            statement.setString(4, localId);
            statement.setInt(5, limit);
            statement.setInt(6, offset);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next())
                    messages.add(mapHistoryRow(result));
            }
        }
        return messages;
    }

    public OptionalInt historyOffset(String localId, String peerId, String messageId) throws SQLException {
        try (Connection connection = databaseManager.getConnection()) {
            return historyOffset(connection, localId, peerId, messageId);
        }
    }

    private OptionalInt historyOffset(Connection connection, String localId, String peerId, String messageId)
            throws SQLException {
        try (var query = connection.prepareStatement(
                """
                        SELECT COUNT(*) FROM messages newer
                        JOIN messages target ON target.message_id=?
                        WHERE target.status<>'DELETED'
                            AND (target.control=0 OR target.attachment_metadata IS NOT NULL)
                            AND (target.local_payload IS NOT NULL OR target.attachment_metadata IS NOT NULL)
                            AND ((target.source_id=? AND target.destination_id=?) OR (target.source_id=? AND target.destination_id=?))
                            AND newer.status<>'DELETED'
                            AND (newer.control=0 OR newer.attachment_metadata IS NOT NULL)
                            AND (newer.local_payload IS NOT NULL OR newer.attachment_metadata IS NOT NULL)
                            AND ((newer.source_id=? AND newer.destination_id=?) OR (newer.source_id=? AND newer.destination_id=?))
                            AND (newer.created_at>target.created_at OR
                                 (newer.created_at=target.created_at AND newer.rowid>=target.rowid))
                        """)) {
            query.setString(1, messageId);
            query.setString(2, localId);
            query.setString(3, peerId);
            query.setString(4, peerId);
            query.setString(5, localId);
            query.setString(6, localId);
            query.setString(7, peerId);
            query.setString(8, peerId);
            query.setString(9, localId);
            try (var result = query.executeQuery()) {
                result.next();
                long count = result.getLong(1);
                return count == 0 ? OptionalInt.empty()
                        : OptionalInt.of(Math.toIntExact(count - 1));
            }
        }
    }

    public enum ConversationState {
        NORMAL, PINNED, ARCHIVED
    }

    private static String conversationKey(String peer) {
        return "conversation_state_" + peer;
    }

    private static void unarchiveOnMessage(Connection connection, Message message) throws SQLException {
        String peer = "RECEIVED".equals(message.status()) ? message.sourceId() : message.destinationId();
        try (var q = connection
                .prepareStatement("DELETE FROM settings WHERE setting_key=? AND setting_value='ARCHIVED'")) {
            q.setString(1, conversationKey(peer));
            q.executeUpdate();
        }
    }

    public ConversationState conversationState(String peer) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var q = connection.prepareStatement("SELECT setting_value FROM settings WHERE setting_key=?")) {
            q.setString(1, conversationKey(peer));
            try (var rows = q.executeQuery()) {
                if (rows.next()) {
                    String value = rows.getString(1);
                    if ("PINNED".equals(value))
                        return ConversationState.PINNED;
                    if ("ARCHIVED".equals(value))
                        return ConversationState.ARCHIVED;
                }
                return ConversationState.NORMAL;
            }
        }
    }

    public void setConversationState(String localId, String peer, ConversationState state) throws SQLException {
        Objects.requireNonNull(state);
        try (var connection = databaseManager.getConnection()) {
            if (state == ConversationState.NORMAL) {
                try (var q = connection.prepareStatement("DELETE FROM settings WHERE setting_key=?")) {
                    q.setString(1, conversationKey(peer));
                    q.executeUpdate();
                }
                return;
            }
            try (var q = connection.prepareStatement("""
                    INSERT INTO settings(setting_key,setting_value)
                    SELECT ?,? WHERE EXISTS (
                        SELECT 1 FROM messages WHERE status<>'DELETED'
                            AND (control=0 OR attachment_metadata IS NOT NULL)
                            AND (local_payload IS NOT NULL OR attachment_metadata IS NOT NULL)
                            AND ((source_id=? AND destination_id=?) OR (source_id=? AND destination_id=?))
                    )
                    ON CONFLICT(setting_key) DO UPDATE SET setting_value=excluded.setting_value
                    """)) {
                q.setString(1, conversationKey(peer));
                q.setString(2, state.name());
                q.setString(3, localId);
                q.setString(4, peer);
                q.setString(5, peer);
                q.setString(6, localId);
                if (q.executeUpdate() != 1)
                    throw new IllegalArgumentException("Conversation has no visible history");
            }
        }
    }

    public long archivedUnreadCount(String localId) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var query = connection.prepareStatement("""
                        SELECT COALESCE(SUM(m.unread),0)
                        FROM messages m
                        JOIN settings s ON s.setting_key='conversation_state_'||
                            CASE WHEN m.source_id=? THEN m.destination_id ELSE m.source_id END
                        WHERE s.setting_value='ARCHIVED'
                          AND (m.source_id=? OR m.destination_id=?)
                          AND (m.control=0 OR m.attachment_metadata IS NOT NULL)
                          AND (m.local_payload IS NOT NULL OR m.attachment_metadata IS NOT NULL)
                          AND m.status<>'DELETED'
                        """)) {
            for (int i = 1; i <= 3; i++)
                query.setString(i, localId);
            try (var result = query.executeQuery()) {
                return result.next() ? result.getLong(1) : 0;
            }
        }
    }

    public List<ConversationRow> findConversations(String localId, int limit, int offset) throws SQLException {
        return findConversations(localId, limit, offset, false);
    }

    public List<ConversationRow> findConversations(String localId, int limit, int offset, boolean archived)
            throws SQLException {
        validateConversationPage(limit, offset);
        return readConversations(localId, limit, offset, archived, null);
    }

    public List<ConversationRow> searchConversations(String localId, String query, int limit, int offset)
            throws SQLException {
        if (query == null || query.isBlank() || query.length() > 256)
            throw new IllegalArgumentException("Invalid conversation search");
        validateConversationPage(limit, offset);
        return readConversations(localId, limit, offset, false, query.strip().toLowerCase(Locale.ROOT));
    }

    public List<ConversationRow> findConversationsPrefix(String localId, int limit, boolean archived)
            throws SQLException {
        if (limit < 1)
            throw new IllegalArgumentException("Invalid conversation prefix");
        return findConversationsPrefix(localId, limit, archived, Set.of());
    }

    public List<ConversationRow> findConversationsPrefix(String localId, int limit, boolean archived,
            Set<String> priority) throws SQLException {
        if (limit < 1 || priority.size() > 64)
            throw new IllegalArgumentException("Invalid conversation prefix");
        return readConversations(localId, limit, 0, archived, null, List.copyOf(priority));
    }

    private static void validateConversationPage(int limit, int offset) {
        if (limit < 1 || limit > 500 || offset < 0)
            throw new IllegalArgumentException("Invalid conversation page");
    }

    private List<ConversationRow> readConversations(String localId, int limit, int offset, boolean archived,
            String term)
            throws SQLException {
        return readConversations(localId, limit, offset, archived, term, List.of());
    }

    private List<ConversationRow> readConversations(String localId, int limit, int offset, boolean archived,
            String term, List<String> priority)
            throws SQLException {
        String priorityOrder = priority.isEmpty() ? ""
                : "(r.peer_id IN (" + String.join(",", Collections.nCopies(priority.size(), "?")) + ")) DESC,";
        String sql = """
                WITH ranked AS (
                    SELECT m.created_at,
                           CASE WHEN source_id = ? THEN destination_id ELSE source_id END AS peer_id,
                           ROW_NUMBER() OVER (
                               PARTITION BY CASE WHEN source_id = ? THEN destination_id ELSE source_id END
                               ORDER BY created_at DESC, m.rowid DESC
                           ) AS position,
                           SUM(unread) OVER (
                               PARTITION BY CASE WHEN source_id = ? THEN destination_id ELSE source_id END
                           ) AS unread_count,
                           m.rowid AS sequence
                    FROM messages m
                    WHERE (control=0 OR attachment_metadata IS NOT NULL) AND (local_payload IS NOT NULL OR attachment_metadata IS NOT NULL) AND status<>'DELETED'
                      AND (source_id = ? OR destination_id = ?)
                )
                SELECT %s,
                       r.peer_id, r.unread_count,
                       COALESCE(NULLIF(c.nickname, ''),
                       NULLIF(p.display_name, ''), r.peer_id) AS label,
                       COALESCE(settings_state.setting_value,'NORMAL') AS conversation_state
                FROM ranked r
                JOIN messages m ON m.rowid = r.sequence
                LEFT JOIN contacts c ON c.node_id = r.peer_id
                LEFT JOIN peers p ON p.node_id = r.peer_id
                LEFT JOIN settings settings_state ON settings_state.setting_key='conversation_state_'||r.peer_id
                %s
                WHERE r.position = 1 AND %s
                ORDER BY (COALESCE(settings_state.setting_value,'NORMAL')='PINNED') DESC,%s r.created_at DESC, r.sequence DESC
                LIMIT ? OFFSET ?
                """
                .formatted(HISTORY_COLUMNS, HISTORY_JOINS, term == null
                        ? "(COALESCE(settings_state.setting_value,'NORMAL')='ARCHIVED')=?"
                        : "(instr(r.peer_id,?)>0 OR instr(sencentra_fold(p.display_name),?)>0 OR instr(sencentra_fold(c.nickname),?)>0)",
                        priorityOrder);

        List<ConversationRow> conversations = new ArrayList<>();
        try (Connection connection = databaseManager.getConnection()) {
            if (term != null)
                Function.create(connection, "sencentra_fold", new Function() {
                    @Override
                    protected void xFunc() throws SQLException {
                        String value = value_text(0);
                        result(value == null ? "" : value.toLowerCase(Locale.ROOT));
                    }
                });
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                for (int parameter = 1; parameter <= 5; parameter++)
                    statement.setString(parameter, localId);
                int parameter = 6;
                if (term == null)
                    statement.setInt(parameter++, archived ? 1 : 0);
                else
                    for (int i = 0; i < 3; i++)
                        statement.setString(parameter++, term);
                for (String peer : priority)
                    statement.setString(parameter++, peer);
                statement.setInt(parameter++, limit);
                statement.setInt(parameter, offset);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        String state = result.getString("conversation_state");
                        conversations.add(new ConversationRow(result.getString("peer_id"),
                                result.getString("label"), mapHistoryRow(result),
                                result.getLong("unread_count"), "PINNED".equals(state), "ARCHIVED".equals(state)));
                    }
                }
            }
        }
        return List.copyOf(conversations);
    }

    public int markRead(String localId, String peerId, List<String> messageIds) throws SQLException {
        return markRead(localId, peerId, messageIds, true);
    }

    public int markRead(String localId, String peerId, List<String> messageIds, boolean receipt)
            throws SQLException {
        if (messageIds.isEmpty())
            return 0;

        String sql = """
                UPDATE messages SET unread = 0, read_receipt_pending = ?
                WHERE source_id = ? AND destination_id = ?
                  AND status = 'RECEIVED' AND (control=0 OR attachment_metadata IS NOT NULL) AND unread = 1 AND message_id = ?
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(false);
            try {
                statement.setInt(1, receipt ? 1 : 0);
                statement.setString(2, peerId);
                statement.setString(3, localId);
                int changed = 0;
                for (String id : messageIds) {
                    statement.setString(4, id);
                    changed += statement.executeUpdate();
                }
                connection.commit();
                return changed;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public int markConversationRead(String localId, String peerId) throws SQLException {
        return markConversationRead(localId, peerId, true);
    }

    public int markConversationRead(String localId, String peerId, boolean receipt) throws SQLException {
        String sql = """
                UPDATE messages SET unread = 0, read_receipt_pending = ?
                WHERE source_id = ? AND destination_id = ?
                  AND status = 'RECEIVED' AND (control=0 OR attachment_metadata IS NOT NULL) AND unread = 1
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, receipt ? 1 : 0);
            statement.setString(2, peerId);
            statement.setString(3, localId);
            return statement.executeUpdate();
        }
    }

    public List<Message> pendingControls(String localId, String peerId) throws SQLException {
        var result = new ArrayList<Message>();
        try (var connection = databaseManager.getConnection();
                var q = connection.prepareStatement("""
                        SELECT message_id,source_id,destination_id,encrypted_payload,local_payload,
                            created_at,status,unread,control,(attachment_metadata IS NOT NULL) AS file_visible
                        FROM messages WHERE source_id=? AND (? IS NULL OR destination_id=?)
                            AND control=1 AND file_offer_record=0 AND local_payload IS NOT NULL
                            AND status IN ('QUEUED','SENT')
                        LIMIT 1001
                        """)) {
            q.setString(1, localId);
            q.setString(2, peerId);
            q.setString(3, peerId);
            try (var rows = q.executeQuery()) {
                while (rows.next())
                    result.add(mapMessage(rows));
            }
        }
        if (result.size() > 1000)
            throw new SQLException("Pending control limit exceeded");
        return result;
    }

    public void discardPendingReads(String localId, String peerId, List<String> controls) throws SQLException {
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try (var flags = connection.prepareStatement("""
                    UPDATE messages SET read_receipt_pending=0 WHERE destination_id=?
                        AND (? IS NULL OR source_id=?) AND read_receipt_pending=1
                    """);
                    var erase = connection.prepareStatement("""
                            UPDATE messages SET status='DELETED',encrypted_payload=X'',local_payload=NULL,
                                next_attempt_at=0,unread=0,read_receipt_pending=0
                            WHERE message_id=? AND source_id=? AND control=1 AND file_offer_record=0
                                AND status IN ('QUEUED','SENT')
                            """)) {
                flags.setString(1, localId);
                flags.setString(2, peerId);
                flags.setString(3, peerId);
                flags.executeUpdate();
                for (String id : controls) {
                    erase.setString(1, id);
                    erase.setString(2, localId);
                    erase.addBatch();
                }
                erase.executeBatch();
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    public record PendingRead(String messageId, String peerId) {
    }

    public Optional<PendingRead> findPendingRead(String localId) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var query = connection.prepareStatement("""
                        SELECT message_id, source_id FROM messages
                        WHERE destination_id=? AND (control=0 OR attachment_metadata IS NOT NULL) AND status='RECEIVED'
                            AND read_receipt_pending=1
                        ORDER BY created_at, message_id LIMIT 1
                        """)) {
            query.setString(1, localId);
            try (var result = query.executeQuery()) {
                return result.next()
                        ? Optional.<PendingRead>of(new PendingRead(result.getString(1), result.getString(2)))
                        : Optional.empty();
            }
        }
    }

    public boolean queueReadReceipt(String originalId, Message receipt) throws SQLException {
        if (!receipt.control() || !"QUEUED".equals(receipt.status())) {
            throw new IllegalArgumentException("Invalid queued read receipt");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (var update = connection.prepareStatement(
                        """
                                UPDATE messages SET read_receipt_pending=0
                                WHERE message_id=? AND source_id=? AND destination_id=?
                                    AND (control=0 OR attachment_metadata IS NOT NULL) AND status='RECEIVED' AND unread=0 AND read_receipt_pending=1
                                """)) {
                    update.setString(1, originalId);
                    update.setString(2, receipt.destinationId());
                    update.setString(3, receipt.sourceId());
                    if (update.executeUpdate() != 1) {
                        connection.rollback();
                        return false;
                    }
                }
                saveMessage(connection, receipt);
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public boolean importReadReceipt(Message receipt, String originalId) throws SQLException {
        if (!receipt.control() || !"RECEIVED".equals(receipt.status())) {
            throw new IllegalArgumentException("Invalid received read receipt");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!saveMessageIfAbsent(connection, receipt)) {
                    connection.rollback();
                    return false;
                }
                try (var update = connection.prepareStatement(
                        """
                                UPDATE messages SET status='READ', next_attempt_at=0
                                WHERE message_id=? AND source_id=? AND destination_id=? AND (control=0 OR attachment_metadata IS NOT NULL)
                                    AND status IN ('QUEUED','SENT','DELIVERED')
                                    AND (status='DELIVERED' OR length(encrypted_payload)>0
                                        OR EXISTS (SELECT 1 FROM offline_placement_history h
                                            WHERE h.message_id=messages.message_id))
                                """)) {
                    update.setString(1, originalId);
                    update.setString(2, receipt.destinationId());
                    update.setString(3, receipt.sourceId());
                    update.executeUpdate();
                }
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public record Edit(long revision, byte[] localPayload) {
        public Edit {
            localPayload = localPayload.clone();
        }

        @Override
        public byte[] localPayload() {
            return localPayload.clone();
        }
    }

    public long findEditRevision(String messageId) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var query = connection.prepareStatement("SELECT revision FROM message_edits WHERE message_id=?")) {
            query.setString(1, messageId);
            try (var result = query.executeQuery()) {
                return result.next() ? result.getLong(1) : 0;
            }
        }
    }

    public Optional<Edit> findEdit(String messageId) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var query = connection.prepareStatement(
                        "SELECT revision, local_payload FROM message_edits WHERE message_id=?")) {
            query.setString(1, messageId);
            try (var result = query.executeQuery()) {
                return result.next() ? Optional.<Edit>of(new Edit(result.getLong(1), result.getBytes(2)))
                        : Optional.empty();
            }
        }
    }

    public boolean queueEdit(String originalId, long revision, byte[] localEdit, Message control)
            throws SQLException {
        if (!control.control() || !"QUEUED".equals(control.status()) || revision <= 0) {
            throw new IllegalArgumentException("Invalid queued edit");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (var update = connection.prepareStatement(
                        """
                                INSERT INTO message_edits(message_id,revision,local_payload)
                                SELECT message_id,?,? FROM messages
                                WHERE message_id=? AND source_id=? AND destination_id=? AND (control=0 OR attachment_metadata IS NOT NULL)
                                    AND status IN ('QUEUED','SENT','DELIVERED','READ')
                                    AND COALESCE((SELECT revision FROM message_edits WHERE message_id=?),0)=?
                                ON CONFLICT(message_id) DO UPDATE SET revision=excluded.revision,
                                    local_payload=excluded.local_payload
                                """)) {
                    update.setLong(1, revision);
                    update.setBytes(2, localEdit);
                    update.setString(3, originalId);
                    update.setString(4, control.sourceId());
                    update.setString(5, control.destinationId());
                    update.setString(6, originalId);
                    update.setLong(7, revision - 1);
                    if (update.executeUpdate() != 1) {
                        connection.rollback();
                        return false;
                    }
                }
                saveMessage(connection, control, originalId);
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public boolean importEdit(Message control, String originalId, long revision, byte[] localEdit)
            throws SQLException {
        if (!control.control() || !"RECEIVED".equals(control.status()) || revision <= 0) {
            throw new IllegalArgumentException("Invalid received edit");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!saveMessageIfAbsent(connection, control)) {
                    connection.rollback();
                    return false;
                }
                String originalStatus = null;
                try (var original = connection.prepareStatement("""
                        SELECT status FROM messages WHERE message_id=? AND source_id=? AND destination_id=?
                            AND (control=0 OR file_offer_record=1) AND status IN ('RECEIVED','DELETED')
                        """)) {
                    original.setString(1, originalId);
                    original.setString(2, control.sourceId());
                    original.setString(3, control.destinationId());
                    try (var result = original.executeQuery()) {
                        if (result.next())
                            originalStatus = result.getString(1);
                    }
                }
                if ("DELETED".equals(originalStatus)
                        || (originalStatus == null && hasPendingDeletion(connection, originalId,
                                control.sourceId(), control.destinationId()))) {
                    try (var erase = connection.prepareStatement("""
                            UPDATE messages SET status='DELETED',encrypted_payload=X'',local_payload=NULL
                            WHERE message_id=? AND control=1
                            """)) {
                        erase.setString(1, control.messageId());
                        erase.executeUpdate();
                    }
                    connection.commit();
                    return true;
                }
                if (originalStatus == null) {
                    throw new SecurityException("Edit target is not an incoming message from this sender");
                }
                try (var link = connection.prepareStatement("UPDATE messages SET depends_on=? WHERE message_id=?")) {
                    link.setString(1, originalId);
                    link.setString(2, control.messageId());
                    link.executeUpdate();
                }
                try (var update = connection.prepareStatement("""
                        INSERT INTO message_edits(message_id,revision,local_payload) VALUES(?,?,?)
                        ON CONFLICT(message_id) DO UPDATE SET revision=excluded.revision,
                            local_payload=excluded.local_payload
                        WHERE excluded.revision>message_edits.revision
                        """)) {
                    update.setString(1, originalId);
                    update.setLong(2, revision);
                    update.setBytes(3, localEdit);
                    update.executeUpdate();
                }
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public record ConversationRow(String peerId, String label, HistoryRow lastHistory,
            long unreadCount, boolean pinned, boolean archived) {
        public Message lastMessage() {
            return lastHistory.message();
        }
    }

    public boolean retryExpiredText(String local, String peer, String id) throws SQLException {
        try (var c = databaseManager.getConnection(); var q = c.prepareStatement("""
                UPDATE messages SET status='QUEUED',next_attempt_at=0
                WHERE message_id=? AND source_id=? AND destination_id=? AND status='EXPIRED'
                    AND control=0 AND file_offer_record=0 AND length(encrypted_payload)=0
                    AND length(local_payload)>0 AND unread=0
                    AND NOT EXISTS (SELECT 1 FROM message_edits WHERE message_id=messages.message_id)
                    AND (SELECT COUNT(*) FROM messages WHERE source_id=? AND
                        (status='QUEUED' OR (status='SENT' AND next_attempt_at>0)))<?
                    AND (SELECT COALESCE(SUM(length(local_payload)),0) FROM messages WHERE source_id=? AND
                        (status='QUEUED' OR (status='SENT' AND next_attempt_at>0)))
                        +length(local_payload)<=?
                """)) {
            q.setString(1, id);
            q.setString(2, local);
            q.setString(3, peer);
            q.setString(4, local);
            q.setInt(5, NetworkLimits.MAX_QUEUED_MESSAGES);
            q.setString(6, local);
            q.setLong(7, NetworkLimits.MAX_QUEUED_BYTES);
            return q.executeUpdate() == 1;
        }
    }

    public Optional<Message> findNextPending(String sourceId, long now)
            throws SQLException {
        return findNextPending(sourceId, now, Set.of());
    }

    public Optional<Message> findNextPending(String sourceId, long now,
            Set<String> excludedRecipients) throws SQLException {
        var excluded = List.copyOf(excludedRecipients);
        String exclusion = excluded.isEmpty() ? ""
                : " AND destination_id NOT IN ("
                        + String.join(",", Collections.nCopies(excluded.size(), "?")) + ")\n";
        String sql = """
                SELECT message_id, source_id, destination_id,
                       encrypted_payload, local_payload, created_at, status, unread, control, (attachment_metadata IS NOT NULL) AS file_visible
                FROM messages
                WHERE source_id = ? AND local_payload IS NOT NULL
                  AND (status = 'QUEUED' OR (status = 'SENT' AND next_attempt_at > 0))
                  AND next_attempt_at <= ?
                  AND (depends_on IS NULL OR EXISTS (SELECT 1 FROM messages original
                    WHERE original.message_id=messages.depends_on AND original.status IN ('DELIVERED','READ')))
                """
                + exclusion + """
                        ORDER BY CASE WHEN next_attempt_at = 0 THEN created_at ELSE next_attempt_at END,
                                 created_at, message_id
                        LIMIT 1
                        """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setLong(2, now);
            for (int i = 0; i < excluded.size(); i++)
                statement.setString(i + 3, excluded.get(i));
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(mapMessage(result)) : Optional.empty();
            }
        }
    }

    public void wakePendingRecipients(String sourceId, Set<String> recipients, long now) throws SQLException {
        if (recipients.isEmpty())
            return;
        if (now <= 0)
            throw new IllegalArgumentException("Invalid retry time");
        List<String> ids = List.copyOf(recipients);
        try (Connection connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                for (int start = 0; start < ids.size(); start += 128) {
                    List<String> batch = ids.subList(start, Math.min(start + 128, ids.size()));
                    String sql = "UPDATE messages SET next_attempt_at=? WHERE source_id=? AND local_payload IS NOT NULL"
                            + " AND status IN ('QUEUED','SENT') AND next_attempt_at>? AND destination_id IN ("
                            + String.join(",", Collections.nCopies(batch.size(), "?")) + ")";
                    try (PreparedStatement update = connection.prepareStatement(sql)) {
                        update.setLong(1, now);
                        update.setString(2, sourceId);
                        update.setLong(3, now);
                        for (int i = 0; i < batch.size(); i++)
                            update.setString(i + 4, batch.get(i));
                        update.executeUpdate();
                    }
                }
                connection.commit();
            } catch (SQLException | RuntimeException failure) {
                connection.rollback();
                throw failure;
            }
        }
    }

    public boolean reserveAttempt(String messageId, long now, long retryAt)
            throws SQLException {
        String sql = """
                UPDATE messages SET next_attempt_at = ?
                WHERE message_id = ? AND next_attempt_at <= ?
                  AND status IN ('QUEUED', 'SENT')
                """;
        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, retryAt);
            statement.setString(2, messageId);
            statement.setLong(3, now);
            return statement.executeUpdate() == 1;
        }
    }

    public boolean recordTransmission(String messageId, byte[] ciphertext, long retryAt)
            throws SQLException {
        String sql = """
                UPDATE messages
                SET encrypted_payload = ?, next_attempt_at = ?
                WHERE message_id = ? AND status IN ('QUEUED', 'SENT')
                """;
        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setBytes(1, ciphertext);
            statement.setLong(2, retryAt);
            statement.setString(3, messageId);
            return statement.executeUpdate() == 1;
        }
    }

    public boolean markSent(String messageId) throws SQLException {
        String sql = """
                UPDATE messages SET status = 'SENT'
                WHERE message_id = ? AND status = 'QUEUED'
                """;
        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, messageId);
            return statement.executeUpdate() == 1;
        }
    }

    public void deferAttempt(String messageId, long retryAt) throws SQLException {
        String sql = """
                UPDATE messages SET next_attempt_at = ?
                WHERE message_id = ? AND status IN ('QUEUED', 'SENT')
                """;
        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, retryAt);
            statement.setString(2, messageId);
            statement.executeUpdate();
        }
    }

    public boolean wakeResumedOutgoing(String transferId, String localId, String peerId, long revision)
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

    public boolean markDelivered(String messageId) throws SQLException {
        String sql = """
                UPDATE messages SET status = 'DELIVERED', next_attempt_at = 0
                WHERE message_id = ? AND status IN ('QUEUED', 'SENT')
                  AND length(encrypted_payload) > 0
                """;
        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, messageId);
            return statement.executeUpdate() == 1;
        }
    }

    public boolean markOfflineDelivered(String messageId, String senderId, String recipientId,
            String relayId, String reservationId) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var statement = connection.prepareStatement("""
                        UPDATE messages SET status='DELIVERED', next_attempt_at=0
                        WHERE message_id=? AND source_id=? AND destination_id=?
                            AND local_payload IS NOT NULL AND status IN ('QUEUED','SENT')
                            AND EXISTS (SELECT 1 FROM offline_placement_history h
                                WHERE h.message_id=messages.message_id AND h.relay_id=?
                                    AND h.reservation_id=? AND h.expires_at>?)
                        """)) {
            statement.setString(1, messageId);
            statement.setString(2, senderId);
            statement.setString(3, recipientId);
            statement.setString(4, relayId);
            statement.setString(5, reservationId);
            statement.setLong(6, System.currentTimeMillis());
            return statement.executeUpdate() == 1;
        }
    }

    public void updateStatus(String messageId, String status)
            throws SQLException {

        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("Message ID must not be empty");
        }

        if (status == null || status.isBlank()) {
            throw new IllegalArgumentException("Status must not be empty");
        }

        String sql = """
                UPDATE messages
                SET status = ?
                WHERE message_id = ?
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, status);
            statement.setString(2, messageId);

            statement.executeUpdate();
        }
    }

    public boolean removeDeliveredFileCopy(String localId, String transferId) throws SQLException {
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

    private void eraseAttachment(Connection connection, String id) throws SQLException {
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

    public List<String> activeConversationFiles(String localId, String peer) throws SQLException {
        var ids = new ArrayList<String>();
        try (var c = databaseManager.getConnection(); var q = c.prepareStatement("""
                SELECT f.transfer_id FROM file_offers f JOIN messages m ON m.message_id=f.transfer_id
                WHERE f.delivered=0 AND f.state IN ('PENDING','ACCEPTED') AND m.status<>'DELETED'
                    AND ((f.source_id=? AND f.destination_id=?) OR (f.source_id=? AND f.destination_id=?))
                ORDER BY f.created_at,f.transfer_id
                """)) {
            bindConversation(q, localId, peer);
            try (var rows = q.executeQuery()) {
                while (rows.next())
                    ids.add(rows.getString(1));
            }
        }
        return List.copyOf(ids);
    }

    private static void bindConversation(PreparedStatement q, String local, String peer) throws SQLException {
        q.setString(1, local);
        q.setString(2, peer);
        q.setString(3, peer);
        q.setString(4, local);
    }

    public int clearConversation(String localId, String peer, List<String> discardControls) throws SQLException {
        String pair = "((source_id=? AND destination_id=?) OR (source_id=? AND destination_id=?))";
        try (var c = databaseManager.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (var q = c.prepareStatement("SELECT 1 FROM file_offers WHERE " + pair +
                        " AND delivered=0 AND state IN ('PENDING','ACCEPTED') LIMIT 1")) {
                    bindConversation(q, localId, peer);
                    try (var rows = q.executeQuery()) {
                        if (rows.next())
                            throw new SQLException("Cancel active file transfers before clearing history");
                    }
                }
                int visible;
                try (var q = c.prepareStatement(
                        "UPDATE messages SET status='DELETED',encrypted_payload=X'',local_payload=NULL,"
                                + "next_attempt_at=0,unread=0,read_receipt_pending=0 WHERE " + pair +
                                " AND status<>'DELETED' AND (control=0 OR file_offer_record=1)")) {
                    bindConversation(q, localId, peer);
                    visible = q.executeUpdate();
                }
                for (String table : List.of("file_spools", "file_offers")) {
                    try (var q = c.prepareStatement("DELETE FROM " + table + " WHERE " + pair +
                            " AND transfer_id IN (SELECT message_id FROM messages WHERE status='DELETED' AND file_offer_record=1)")) {
                        bindConversation(q, localId, peer);
                        q.executeUpdate();
                    }
                }
                try (var q = c.prepareStatement(
                        "DELETE FROM message_edits WHERE message_id IN (SELECT message_id FROM messages WHERE "
                                + pair + " AND status='DELETED')")) {
                    bindConversation(q, localId, peer);
                    q.executeUpdate();
                }
                try (var q = c
                        .prepareStatement("UPDATE messages SET attachment_metadata=NULL,attachment_terminal=NULL WHERE "
                                + pair + " AND status='DELETED'")) {
                    bindConversation(q, localId, peer);
                    q.executeUpdate();
                }
                try (var q = c.prepareStatement(
                        "UPDATE messages SET status='DELETED',encrypted_payload=X'',local_payload=NULL,"
                                + "next_attempt_at=0,unread=0,read_receipt_pending=0 WHERE " + pair
                                + " AND control=1 AND file_offer_record=0 AND status NOT IN ('QUEUED','SENT','DELETED')")) {
                    bindConversation(q, localId, peer);
                    q.executeUpdate();
                }
                try (var q = c.prepareStatement("""
                        UPDATE messages SET status='DELETED',encrypted_payload=X'',local_payload=NULL,
                            next_attempt_at=0,unread=0,read_receipt_pending=0
                        WHERE message_id=? AND source_id=? AND destination_id=? AND control=1
                            AND file_offer_record=0 AND status IN ('QUEUED','SENT')
                        """)) {
                    for (String id : discardControls) {
                        q.setString(1, id);
                        q.setString(2, localId);
                        q.setString(3, peer);
                        q.addBatch();
                    }
                    q.executeBatch();
                }
                try (var q = c.prepareStatement("DELETE FROM settings WHERE setting_key=?")) {
                    q.setString(1, conversationKey(peer));
                    q.executeUpdate();
                }
                c.commit();
                return visible;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    public boolean deleteLocal(String localId, String peerId, String messageId, Message deletion)
            throws SQLException {
        if (deletion != null && (!deletion.control() || !"QUEUED".equals(deletion.status())
                || !localId.equals(deletion.sourceId()) || !peerId.equals(deletion.destinationId()))) {
            throw new IllegalArgumentException("Invalid queued deletion");
        }

        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                int changed;
                try (var update = connection.prepareStatement("""
                        UPDATE messages SET status='DELETED', encrypted_payload=X'', local_payload=NULL,
                            next_attempt_at=0, unread=0, read_receipt_pending=0
                        WHERE message_id=? AND (control=0 OR file_offer_record=1) AND status<>'DELETED'
                            AND (?=1 OR NOT EXISTS (SELECT 1 FROM file_offers f WHERE f.transfer_id=messages.message_id
                                AND f.delivered=0 AND f.state IN ('PENDING','ACCEPTED')))
                            AND ((source_id=? AND destination_id=?)
                                OR (?=0 AND source_id=? AND destination_id=?))
                        """)) {
                    update.setString(1, messageId);
                    update.setInt(2, deletion == null ? 0 : 1);
                    update.setString(3, localId);
                    update.setString(4, peerId);
                    update.setInt(5, deletion == null ? 0 : 1);
                    update.setString(6, peerId);
                    update.setString(7, localId);
                    changed = update.executeUpdate();
                }
                if (changed != 1) {
                    connection.rollback();
                    return false;
                }
                eraseAttachment(connection, messageId);
                eraseRelatedEdits(connection, messageId);
                if (deletion != null)
                    saveMessage(connection, deletion);
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    private void eraseRelatedEdits(Connection connection, String originalId) throws SQLException {
        try (var edits = connection.prepareStatement("DELETE FROM message_edits WHERE message_id=?");
                var controls = connection.prepareStatement("""
                        UPDATE messages SET status='DELETED', encrypted_payload=X'', local_payload=NULL,
                            next_attempt_at=0, unread=0, read_receipt_pending=0
                        WHERE control=1 AND depends_on=?
                        """)) {
            edits.setString(1, originalId);
            edits.executeUpdate();
            controls.setString(1, originalId);
            controls.executeUpdate();
        }
    }

    private boolean hasPendingDeletion(Connection connection, String id, String source, String destination)
            throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT 1 FROM pending_message_deletions
                WHERE message_id=? AND source_id=? AND destination_id=?
                """)) {
            query.setString(1, id);
            query.setString(2, source);
            query.setString(3, destination);
            try (var result = query.executeQuery()) {
                return result.next();
            }
        }
    }

    public boolean importVisibleMessage(Message incoming) throws SQLException {
        if (incoming.control() || !"RECEIVED".equals(incoming.status())
                || incoming.encryptedPayload().length == 0) {
            throw new IllegalArgumentException("Invalid incoming visible message");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                boolean deleted = hasPendingDeletion(connection, incoming.messageId(),
                        incoming.sourceId(), incoming.destinationId());
                Message stored = deleted
                        ? new Message(incoming.messageId(), incoming.sourceId(), incoming.destinationId(),
                                new byte[0], null, incoming.createdAt(), "DELETED", false, false)
                        : incoming;
                boolean inserted = saveMessageIfAbsent(connection, stored);
                if (deleted && inserted) {
                    try (var remove = connection.prepareStatement("""
                            DELETE FROM pending_message_deletions
                            WHERE message_id=? AND source_id=? AND destination_id=?
                            """)) {
                        remove.setString(1, incoming.messageId());
                        remove.setString(2, incoming.sourceId());
                        remove.setString(3, incoming.destinationId());
                        remove.executeUpdate();
                    }
                }
                if (inserted && !deleted)
                    unarchiveOnMessage(connection, incoming);
                connection.commit();
                return inserted && !deleted;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public boolean importDeletion(Message deletion, String originalId) throws SQLException {
        if (!deletion.control() || !"RECEIVED".equals(deletion.status())) {
            throw new IllegalArgumentException("Invalid received deletion");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!saveMessageIfAbsent(connection, deletion)) {
                    connection.rollback();
                    return false;
                }
                boolean known;
                try (var query = connection.prepareStatement(
                        """
                                SELECT source_id,destination_id,control,status,file_offer_record FROM messages WHERE message_id=?
                                """)) {
                    query.setString(1, originalId);
                    try (var result = query.executeQuery()) {
                        known = result.next();
                        if (known && (!deletion.sourceId().equals(result.getString(1))
                                || !deletion.destinationId().equals(result.getString(2))
                                || (result.getInt(3) != 0 && result.getInt(5) == 0)
                                || !("RECEIVED".equals(result.getString(4))
                                        || "DELETED".equals(result.getString(4))))) {
                            throw new SecurityException("Deletion target does not belong to sender");
                        }
                    }
                }
                if (known) {
                    try (var erase = connection.prepareStatement(
                            """
                                    UPDATE messages SET status='DELETED', encrypted_payload=X'', local_payload=NULL,
                                        next_attempt_at=0, unread=0, read_receipt_pending=0
                                    WHERE message_id=? AND source_id=? AND destination_id=? AND (control=0 OR file_offer_record=1)
                                    """)) {
                        erase.setString(1, originalId);
                        erase.setString(2, deletion.sourceId());
                        erase.setString(3, deletion.destinationId());
                        erase.executeUpdate();
                    }
                    eraseAttachment(connection, originalId);
                    eraseRelatedEdits(connection, originalId);
                } else if (!hasPendingDeletion(connection, originalId, deletion.sourceId(),
                        deletion.destinationId())) {
                    try (var insert = connection.prepareStatement("""
                            INSERT INTO pending_message_deletions(message_id,source_id,destination_id)
                            SELECT ?,?,? WHERE
                                (SELECT COUNT(*) FROM pending_message_deletions)<?
                                AND (SELECT COUNT(*) FROM pending_message_deletions WHERE source_id=?)<?
                            """)) {
                        insert.setString(1, originalId);
                        insert.setString(2, deletion.sourceId());
                        insert.setString(3, deletion.destinationId());
                        insert.setInt(4, MAX_PENDING_DELETIONS);
                        insert.setString(5, deletion.sourceId());
                        insert.setInt(6, MAX_PENDING_DELETIONS_PER_PEER);
                        if (insert.executeUpdate() != 1)
                            throw new SQLException("Pending deletion limit reached");
                    }
                }
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    private Message mapMessage(ResultSet resultSet) throws SQLException {

        return new Message(
                resultSet.getString("message_id"),
                resultSet.getString("source_id"),
                resultSet.getString("destination_id"),
                resultSet.getBytes("encrypted_payload"),
                resultSet.getBytes("local_payload"),
                resultSet.getLong("created_at"),
                resultSet.getString("status"),
                resultSet.getInt("unread") != 0, resultSet.getInt("control") != 0,
                resultSet.getInt("file_visible") != 0);
    }

    public boolean saveMessageIfAbsent(Message message) throws SQLException {
        try (Connection connection = databaseManager.getConnection()) {
            return saveMessageIfAbsent(connection, message);
        }
    }

    private boolean saveMessageIfAbsent(Connection connection, Message message) throws SQLException {
        String sql = """
                INSERT OR IGNORE INTO messages (
                    message_id,
                    source_id,
                    destination_id,
                    encrypted_payload,
                    local_payload,
                    created_at,
                    status,
                    unread,
                    control
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, message.messageId());
            statement.setString(2, message.sourceId());
            statement.setString(3, message.destinationId());
            statement.setBytes(4, message.encryptedPayload());
            statement.setBytes(5, message.localPayload());
            statement.setLong(6, message.createdAt());
            statement.setString(7, message.status());
            statement.setInt(8, message.unread() ? 1 : 0);
            statement.setInt(9, message.control() ? 1 : 0);

            return statement.executeUpdate() == 1;
        }
    }
}
