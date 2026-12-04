package io.github.q7nm.sencentra.storage.messaging;

import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.Edit;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;

final class MessageEditStorage {

    private final DatabaseManager databaseManager;

    MessageEditStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    long findEditRevision(String messageId) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var query = connection.prepareStatement("SELECT revision FROM message_edits WHERE message_id=?")) {
            query.setString(1, messageId);
            try (var result = query.executeQuery()) {
                return result.next() ? result.getLong(1) : 0;
            }
        }
    }

    Optional<Edit> findEdit(String messageId) throws SQLException {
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

    boolean queueEdit(String originalId, long revision, byte[] localEdit, Message control)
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
                MessageStorage.saveMessage(connection, control, originalId);
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    boolean importEdit(Message control, String originalId, long revision, byte[] localEdit)
            throws SQLException {
        if (!control.control() || !"RECEIVED".equals(control.status()) || revision <= 0) {
            throw new IllegalArgumentException("Invalid received edit");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!MessageStorage.saveMessageIfAbsent(connection, control)) {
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
                        || (originalStatus == null && MessageDeletionStorage.hasPendingDeletion(connection, originalId,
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

    static void eraseRelatedEdits(Connection connection, String originalId) throws SQLException {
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
}
