package io.github.q7nm.sencentra.storage.messaging;

import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SQLiteOperationEvent;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.ConversationRow;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.ConversationState;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.sqlite.Function;

final class ConversationStorage {

    private final DatabaseManager databaseManager;

    ConversationStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    static String conversationKey(String peer) {
        return "conversation_state_" + peer;
    }

    static void unarchiveOnMessage(Connection connection, Message message) throws SQLException {
        String peer = "RECEIVED".equals(message.status()) ? message.sourceId() : message.destinationId();
        try (var q = connection
                .prepareStatement("DELETE FROM settings WHERE setting_key=? AND setting_value='ARCHIVED'")) {
            q.setString(1, conversationKey(peer));
            q.executeUpdate();
        }
    }

    ConversationState conversationState(String peer) throws SQLException {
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

    void setConversationState(String localId, String peer, ConversationState state) throws SQLException {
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

    long archivedUnreadCount(String localId) throws SQLException {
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

    List<ConversationRow> findConversations(String localId, int limit, int offset) throws SQLException {
        return findConversations(localId, limit, offset, false);
    }

    List<ConversationRow> findConversations(String localId, int limit, int offset, boolean archived)
            throws SQLException {
        validateConversationPage(limit, offset);
        return readConversations(localId, limit, offset, archived, null);
    }

    List<ConversationRow> searchConversations(String localId, String query, int limit, int offset)
            throws SQLException {
        if (query == null || query.isBlank() || query.length() > 256)
            throw new IllegalArgumentException("Invalid conversation search");
        validateConversationPage(limit, offset);
        return readConversations(localId, limit, offset, false, query.strip().toLowerCase(Locale.ROOT));
    }

    List<ConversationRow> findConversationsPrefix(String localId, int limit, boolean archived)
            throws SQLException {
        if (limit < 1)
            throw new IllegalArgumentException("Invalid conversation prefix");
        return findConversationsPrefix(localId, limit, archived, Set.of());
    }

    List<ConversationRow> findConversationsPrefix(String localId, int limit, boolean archived,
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
        var event = SQLiteOperationEvent.start("ConversationStorage.readConversations");
        try {
            String priorityOrder = priority.isEmpty() ? ""
                    : "(r.peer_id IN (" + String.join(",", Collections.nCopies(priority.size(), "?")) + ")) DESC,";
            String sql = """
                    WITH moments AS (
                        SELECT CASE WHEN source_id = ? THEN destination_id ELSE source_id END AS peer_id,
                               created_at, MAX(m.rowid) AS sequence, SUM(unread) AS unread_count
                        FROM messages m
                        WHERE (control=0 OR attachment_metadata IS NOT NULL) AND (local_payload IS NOT NULL OR attachment_metadata IS NOT NULL) AND status<>'DELETED'
                          AND (source_id = ? OR destination_id = ?)
                        GROUP BY peer_id, created_at
                    ), totals AS (
                        SELECT peer_id, MAX(created_at) AS created_at, SUM(unread_count) AS unread_count
                        FROM moments GROUP BY peer_id
                    ), ranked AS (
                        SELECT totals.peer_id, totals.created_at, totals.unread_count, moments.sequence
                        FROM totals
                        JOIN moments ON moments.peer_id=totals.peer_id AND moments.created_at=totals.created_at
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
                    WHERE %s
                    ORDER BY (COALESCE(settings_state.setting_value,'NORMAL')='PINNED') DESC,%s r.created_at DESC, r.sequence DESC
                    LIMIT ? OFFSET ?
                    """
                    .formatted(HistoryStorage.HISTORY_COLUMNS, HistoryStorage.HISTORY_JOINS, term == null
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
                    for (int parameter = 1; parameter <= 3; parameter++)
                        statement.setString(parameter, localId);
                    int parameter = 4;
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
                                    result.getString("label"), HistoryStorage.mapHistoryRow(result),
                                    result.getLong("unread_count"), "PINNED".equals(state), "ARCHIVED".equals(state)));
                        }
                    }
                }
            }
            return List.copyOf(conversations);
        } finally {
            event.commit();
        }
    }
}
