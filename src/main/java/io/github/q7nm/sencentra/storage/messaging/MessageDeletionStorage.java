package io.github.q7nm.sencentra.storage.messaging;

import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.storage.DatabaseManager;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

final class MessageDeletionStorage {

    private final DatabaseManager databaseManager;

    MessageDeletionStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    int clearConversation(String localId, String peer, List<String> discardControls) throws SQLException {
        String pair = "((source_id=? AND destination_id=?) OR (source_id=? AND destination_id=?))";
        try (var c = databaseManager.getConnection(); var transaction = c.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                try (var q = c.prepareStatement("SELECT 1 FROM file_offers WHERE " + pair +
                        " AND delivered=0 AND state IN ('PENDING','ACCEPTED') LIMIT 1")) {
                    MessageStorage.bindConversation(q, localId, peer);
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
                    MessageStorage.bindConversation(q, localId, peer);
                    visible = q.executeUpdate();
                }
                for (String table : List.of("file_spools", "file_offers")) {
                    try (var q = c.prepareStatement("DELETE FROM " + table + " WHERE " + pair +
                            " AND transfer_id IN (SELECT message_id FROM messages WHERE status='DELETED' AND file_offer_record=1)")) {
                        MessageStorage.bindConversation(q, localId, peer);
                        q.executeUpdate();
                    }
                }
                try (var q = c.prepareStatement(
                        "DELETE FROM message_edits WHERE message_id IN (SELECT message_id FROM messages WHERE "
                                + pair + " AND status='DELETED')")) {
                    MessageStorage.bindConversation(q, localId, peer);
                    q.executeUpdate();
                }
                try (var q = c
                        .prepareStatement("UPDATE messages SET attachment_metadata=NULL,attachment_terminal=NULL WHERE "
                                + pair + " AND status='DELETED'")) {
                    MessageStorage.bindConversation(q, localId, peer);
                    q.executeUpdate();
                }
                try (var q = c.prepareStatement(
                        "UPDATE messages SET status='DELETED',encrypted_payload=X'',local_payload=NULL,"
                                + "next_attempt_at=0,unread=0,read_receipt_pending=0 WHERE " + pair
                                + " AND control=1 AND file_offer_record=0 AND status NOT IN ('QUEUED','SENT','DELETED')")) {
                    MessageStorage.bindConversation(q, localId, peer);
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
                    q.setString(1, ConversationStorage.conversationKey(peer));
                    q.executeUpdate();
                }
                transaction.execute("COMMIT");
                return visible;
            } catch (SQLException | RuntimeException e) {
                try {
                    transaction.execute("ROLLBACK");
                } catch (SQLException rollback) {
                    e.addSuppressed(rollback);
                }
                throw e;
            }
        }
    }

    boolean deleteLocal(String localId, String peerId, String messageId, Message deletion)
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
                FileOfferStorage.eraseAttachment(connection, messageId);
                MessageEditStorage.eraseRelatedEdits(connection, messageId);
                if (deletion != null)
                    MessageStorage.saveMessage(connection, deletion);
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    static boolean hasPendingDeletion(Connection connection, String id, String source, String destination)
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

    boolean importDeletion(Message deletion, String originalId) throws SQLException {
        if (!deletion.control() || !"RECEIVED".equals(deletion.status())) {
            throw new IllegalArgumentException("Invalid received deletion");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!MessageStorage.saveMessageIfAbsent(connection, deletion)) {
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
                    FileOfferStorage.eraseAttachment(connection, originalId);
                    MessageEditStorage.eraseRelatedEdits(connection, originalId);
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
                        insert.setInt(4, MessageStorage.MAX_PENDING_DELETIONS);
                        insert.setString(5, deletion.sourceId());
                        insert.setInt(6, MessageStorage.MAX_PENDING_DELETIONS_PER_PEER);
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
}
