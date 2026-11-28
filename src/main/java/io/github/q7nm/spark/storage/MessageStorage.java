package io.github.q7nm.spark.storage;

import io.github.q7nm.spark.messaging.Message;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public class MessageStorage {

    private final DatabaseManager databaseManager;

    public MessageStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    public void saveMessage(Message message) throws SQLException {

        String sql = """
                INSERT INTO messages (
                    message_id,
                    source_id,
                    destination_id,
                    encrypted_payload,
                    local_payload,
                    created_at,
                    status
                )
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, message.messageId());
            statement.setString(2, message.sourceId());
            statement.setString(3, message.destinationId());
            statement.setBytes(4, message.encryptedPayload());
            statement.setBytes(5, message.localPayload());
            statement.setLong(6, message.createdAt());
            statement.setString(7, message.status());

            statement.executeUpdate();
        }
    }

    public Optional<Message> findMessageById(String messageId)
            throws SQLException {

        String sql = """
                SELECT message_id, source_id, destination_id,
                       encrypted_payload, local_payload, created_at, status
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
                       encrypted_payload, local_payload, created_at, status
                FROM messages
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

    public List<Message> findMessagesWithPeer(
            String peerId,
            int limit) throws SQLException {

        if (peerId == null || peerId.isBlank()) {
            throw new IllegalArgumentException("Peer ID must not be empty");
        }

        if (limit < 1) {
            throw new IllegalArgumentException("Limit must be positive");
        }

        String sql = """
                SELECT message_id, source_id, destination_id,
                       encrypted_payload, local_payload, created_at, status
                FROM messages
                WHERE source_id = ? OR destination_id = ?
                ORDER BY created_at DESC
                LIMIT ?
                """;

        List<Message> messages = new ArrayList<>();

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, peerId);
            statement.setString(2, peerId);
            statement.setInt(3, limit);

            try (ResultSet resultSet = statement.executeQuery()) {

                while (resultSet.next()) {
                    messages.add(mapMessage(resultSet));
                }
            }
        }

        return messages;
    }

    public Optional<Message> findNextPending(String sourceId, long now)
            throws SQLException {
        String sql = """
                SELECT message_id, source_id, destination_id,
                       encrypted_payload, local_payload, created_at, status
                FROM messages
                WHERE source_id = ? AND local_payload IS NOT NULL
                  AND (status = 'QUEUED' OR (status = 'SENT' AND next_attempt_at > 0))
                  AND next_attempt_at <= ?
                ORDER BY CASE WHEN next_attempt_at = 0 THEN created_at ELSE next_attempt_at END,
                         created_at, message_id
                LIMIT 1
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setLong(2, now);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(mapMessage(result)) : Optional.empty();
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

    public void markSent(String messageId) throws SQLException {
        String sql = """
                UPDATE messages SET status = 'SENT'
                WHERE message_id = ? AND status = 'QUEUED'
                """;
        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, messageId);
            statement.executeUpdate();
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

    public void deleteMessage(String messageId) throws SQLException {

        String sql = """
                DELETE FROM messages
                WHERE message_id = ?
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, messageId);

            statement.executeUpdate();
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
                resultSet.getString("status"));
    }

    public boolean saveMessageIfAbsent(Message message) throws SQLException {

        String sql = """
                INSERT OR IGNORE INTO messages (
                    message_id,
                    source_id,
                    destination_id,
                    encrypted_payload,
                    local_payload,
                    created_at,
                    status
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, message.messageId());
            statement.setString(2, message.sourceId());
            statement.setString(3, message.destinationId());
            statement.setBytes(4, message.encryptedPayload());
            statement.setBytes(5, message.localPayload());
            statement.setLong(6, message.createdAt());
            statement.setString(7, message.status());

            return statement.executeUpdate() == 1;
        }
    }
}
