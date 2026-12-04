package io.github.q7nm.sencentra.storage.messaging;

import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.PendingRead;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

final class ReadReceiptStorage {

    private final DatabaseManager databaseManager;

    ReadReceiptStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    int markRead(String localId, String peerId, List<String> messageIds) throws SQLException {
        return markRead(localId, peerId, messageIds, true);
    }

    int markRead(String localId, String peerId, List<String> messageIds, boolean receipt)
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

    int markConversationRead(String localId, String peerId) throws SQLException {
        return markConversationRead(localId, peerId, true);
    }

    int markConversationRead(String localId, String peerId, boolean receipt) throws SQLException {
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

    List<Message> pendingControls(String localId, String peerId) throws SQLException {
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
                    result.add(MessageStorage.mapMessage(rows));
            }
        }
        if (result.size() > 1000)
            throw new SQLException("Pending control limit exceeded");
        return result;
    }

    void discardPendingReads(String localId, String peerId, List<String> controls) throws SQLException {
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

    Optional<PendingRead> findPendingRead(String localId) throws SQLException {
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

    boolean queueReadReceipt(String originalId, Message receipt) throws SQLException {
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
                MessageStorage.saveMessage(connection, receipt);
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    boolean importReadReceipt(Message receipt, String originalId) throws SQLException {
        if (!receipt.control() || !"RECEIVED".equals(receipt.status())) {
            throw new IllegalArgumentException("Invalid received read receipt");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!MessageStorage.saveMessageIfAbsent(connection, receipt)) {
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
}
