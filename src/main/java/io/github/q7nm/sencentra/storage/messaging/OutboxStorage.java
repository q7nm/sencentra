package io.github.q7nm.sencentra.storage.messaging;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.storage.DatabaseManager;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

final class OutboxStorage {

    private final DatabaseManager databaseManager;

    OutboxStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    boolean retryExpiredText(String local, String peer, String id) throws SQLException {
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

    Optional<Message> findNextPending(String sourceId, long now)
            throws SQLException {
        return findNextPending(sourceId, now, Set.of());
    }

    Optional<Message> findNextPending(String sourceId, long now,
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
                return result.next() ? Optional.of(MessageStorage.mapMessage(result)) : Optional.empty();
            }
        }
    }

    void wakePendingRecipients(String sourceId, Set<String> recipients, long now) throws SQLException {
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

    boolean reserveAttempt(String messageId, long now, long retryAt)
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

    boolean recordTransmission(String messageId, byte[] ciphertext, long retryAt)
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

    boolean expediteTransmission(String messageId, String sourceId, String destinationId, byte[] ciphertext,
            long expectedRetryAt, long now) throws SQLException {
        if (now <= 0 || expectedRetryAt <= now || ciphertext.length == 0)
            return false;
        try (var connection = databaseManager.getConnection(); var statement = connection.prepareStatement("""
                UPDATE messages SET next_attempt_at=?
                WHERE message_id=? AND source_id=? AND destination_id=?
                    AND status IN ('QUEUED','SENT') AND local_payload IS NOT NULL
                    AND encrypted_payload=? AND next_attempt_at=? AND next_attempt_at>?
                """)) {
            statement.setLong(1, now);
            statement.setString(2, messageId);
            statement.setString(3, sourceId);
            statement.setString(4, destinationId);
            statement.setBytes(5, ciphertext);
            statement.setLong(6, expectedRetryAt);
            statement.setLong(7, now);
            return statement.executeUpdate() == 1;
        }
    }

    boolean markSent(String messageId) throws SQLException {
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

    void deferAttempt(String messageId, long retryAt) throws SQLException {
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

    boolean markDelivered(String messageId) throws SQLException {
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

    boolean markOfflineDelivered(String messageId, String senderId, String recipientId,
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

}
