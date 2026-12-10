package io.github.q7nm.sencentra.storage.messaging;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

import io.github.q7nm.sencentra.messaging.model.Message;

final class ConversationSql {

    private ConversationSql() {
    }

    static String conversationKey(String peer) {
        return "conversation_state_" + peer;
    }

    static void bindConversation(PreparedStatement statement, String local, String peer) throws SQLException {
        statement.setString(1, local);
        statement.setString(2, peer);
        statement.setString(3, peer);
        statement.setString(4, local);
    }

    static void unarchiveOnMessage(Connection connection, Message message) throws SQLException {
        String peer = "RECEIVED".equals(message.status()) ? message.sourceId() : message.destinationId();
        try (var statement = connection
                .prepareStatement("DELETE FROM settings WHERE setting_key=? AND setting_value='ARCHIVED'")) {
            statement.setString(1, conversationKey(peer));
            statement.executeUpdate();
        }
    }
}
