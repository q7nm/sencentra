package io.github.q7nm.sencentra.storage.messaging;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.messaging.model.Message;

final class MessageSql {

    private MessageSql() {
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

    static void bindConversation(PreparedStatement q, String local, String peer) throws SQLException {
        q.setString(1, local);
        q.setString(2, peer);
        q.setString(3, peer);
        q.setString(4, local);
    }

    static Message mapMessage(ResultSet resultSet) throws SQLException {

        return new Message(resultSet.getString("message_id"), resultSet.getString("source_id"),
                resultSet.getString("destination_id"), resultSet.getBytes("encrypted_payload"),
                resultSet.getBytes("local_payload"), resultSet.getLong("created_at"), resultSet.getString("status"),
                resultSet.getInt("unread") != 0, resultSet.getInt("control") != 0,
                resultSet.getInt("file_visible") != 0);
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
