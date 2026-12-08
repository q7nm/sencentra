package io.github.q7nm.sencentra.storage.messaging;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.messaging.model.Message;

final class MessageRowStorage {

    private MessageRowStorage() {
    }

    static void saveMessage(Connection connection, Message message) throws SQLException {
        saveMessage(connection, message, null);
    }

    static void saveMessage(Connection connection, Message message, String dependsOn) throws SQLException {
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

            bindMessageColumns(statement, message);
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

    static boolean saveMessageIfAbsent(Connection connection, Message message) throws SQLException {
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

            bindMessageColumns(statement, message);

            return statement.executeUpdate() == 1;
        }
    }

    private static void bindMessageColumns(PreparedStatement statement, Message message) throws SQLException {
        statement.setString(1, message.messageId());
        statement.setString(2, message.sourceId());
        statement.setString(3, message.destinationId());
        statement.setBytes(4, message.encryptedPayload());
        statement.setBytes(5, message.localPayload());
        statement.setLong(6, message.createdAt());
        statement.setString(7, message.status());
        statement.setInt(8, message.unread() ? 1 : 0);
        statement.setInt(9, message.control() ? 1 : 0);
    }
}
