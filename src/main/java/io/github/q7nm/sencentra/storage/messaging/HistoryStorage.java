package io.github.q7nm.sencentra.storage.messaging;

import io.github.q7nm.sencentra.messaging.model.HistorySearchPage;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SQLiteOperationEvent;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.AttachmentRow;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.Edit;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.ExportVisitor;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.HistoryRow;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.HistorySlice;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.SearchRow;

import java.io.InterruptedIOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

final class HistoryStorage {

    private final DatabaseManager databaseManager;

    HistoryStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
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

    static final String HISTORY_COLUMNS = """
            m.message_id,m.source_id,m.destination_id,m.encrypted_payload,m.local_payload,
            m.created_at,m.status,m.unread,m.control,(m.attachment_metadata IS NOT NULL) AS file_visible,
            e.revision AS edit_revision,e.local_payload AS edit_payload,
            """ + ATTACHMENT_COLUMNS;

    static final String HISTORY_JOINS = "LEFT JOIN message_edits e ON e.message_id=m.message_id\n"
            + ATTACHMENT_JOINS;

    private static AttachmentRow mapAttachment(ResultSet row) throws SQLException {
        return new AttachmentRow(row.getBytes("attachment_metadata"), row.getString("source_id"),
                row.getString("destination_id"), row.getString("attachment_state"),
                row.getInt("attachment_delivered") != 0, row.getInt("attachment_source_paused") != 0,
                row.getInt("attachment_destination_paused") != 0, row.getString("spool_state"),
                row.getInt("attachment_exported") != 0, row.getInt("attachment_prefix"),
                row.getInt("selective_count"), row.getInt("selective_last"), row.getLong("received_bytes"));
    }

    static HistoryRow mapHistoryRow(ResultSet row) throws SQLException {
        Message message = MessageStorage.mapMessage(row);
        byte[] editPayload = row.getBytes("edit_payload");
        Optional<Edit> edit = editPayload == null ? Optional.empty()
                : Optional.<Edit>of(new Edit(row.getLong("edit_revision"), editPayload));
        Optional<AttachmentRow> attachment = message.fileOffer()
                ? Optional.of(mapAttachment(row))
                : Optional.empty();
        return new HistoryRow(message, edit, attachment);
    }

    Optional<AttachmentRow> findAttachment(String messageId) throws SQLException {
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

    Optional<Message> findMessageById(String messageId)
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
                    return Optional.of(MessageStorage.mapMessage(resultSet));
                }

                return Optional.empty();
            }
        }
    }

    List<Message> findAllMessages(int limit) throws SQLException {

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
                    messages.add(MessageStorage.mapMessage(resultSet));
                }
            }
        }

        return messages;
    }

    void visitExportRows(String localId, String peerId, ExportVisitor visitor) throws Exception {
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

    List<SearchRow> findSearchRows(String localId, String peerId,
            HistorySearchPage.Cursor before, int limit)
            throws SQLException {
        if (limit < 1 || limit > 32)
            throw new IllegalArgumentException("Invalid search batch");
        try (var connection = databaseManager.getConnection()) {
            if (peerId == null) {
                var recent = readSearchRows(connection, localId, null, before, limit, true);
                if (recent.size() == limit)
                    return recent;
            }
            return readSearchRows(connection, localId, peerId, before, limit, false);
        }
    }

    private List<SearchRow> readSearchRows(Connection connection, String localId, String peerId,
            HistorySearchPage.Cursor before, int limit, boolean recentOnly) throws SQLException {
        String candidates = recentOnly ? """
                WITH candidates AS MATERIALIZED (
                    SELECT rowid AS sequence FROM messages INDEXED BY idx_messages_created_at
                    %s
                    ORDER BY created_at DESC,message_id DESC LIMIT ?
                )
                """.formatted(before == null ? "" : "WHERE (created_at,message_id)<(?,?)") : "";
        String sql = candidates + """
                SELECT m.message_id,m.source_id,m.destination_id,m.created_at,m.status,
                    CASE WHEN m.attachment_metadata IS NULL AND e.message_id IS NULL THEN m.local_payload END,
                    m.attachment_metadata,COALESCE(e.revision,0),e.local_payload
                FROM %s LEFT JOIN message_edits e ON e.message_id=m.message_id
                WHERE m.status<>'DELETED' AND (m.control=0 OR m.attachment_metadata IS NOT NULL)
                    AND (m.local_payload IS NOT NULL OR m.attachment_metadata IS NOT NULL)
                    AND %s
                    %s
                ORDER BY m.created_at DESC,m.message_id DESC LIMIT ?
                """.formatted(recentOnly ? "candidates c CROSS JOIN messages m ON m.rowid=c.sequence" : "messages m",
                peerId == null ? "(m.source_id=? OR m.destination_id=?)"
                        : "((m.source_id=? AND m.destination_id=?) OR (m.source_id=? AND m.destination_id=?))",
                recentOnly || before == null ? "" : "AND (m.created_at,m.message_id)<(?,?)");
        List<SearchRow> rows = new ArrayList<>();
        try (var query = connection.prepareStatement(sql)) {
            int index = 1;
            if (recentOnly) {
                if (before != null) {
                    query.setLong(index++, before.createdAt());
                    query.setString(index++, before.messageId());
                }
                query.setInt(index++, limit * 16);
            }
            query.setString(index++, localId);
            if (peerId != null) {
                query.setString(index++, peerId);
                query.setString(index++, peerId);
            }
            query.setString(index++, localId);
            if (!recentOnly && before != null) {
                query.setLong(index++, before.createdAt());
                query.setString(index++, before.messageId());
            }
            query.setInt(index, limit);
            try (var result = query.executeQuery()) {
                while (result.next())
                    rows.add(new SearchRow(result.getString(1), result.getString(2),
                            result.getString(3), result.getLong(4), result.getString(5), result.getBytes(6),
                            result.getBytes(7), result.getLong(8), result.getBytes(9)));
            }
        }
        return rows;
    }

    List<Message> findMessagesWithPeer(String localId, String peerId,
            int limit, int offset) throws SQLException {
        return new ArrayList<>(findHistoryRows(localId, peerId, limit, offset).stream()
                .map(row -> Objects.requireNonNull(row).message()).toList());
    }

    List<Message> findMessagesWithPeerPrefix(String localId, String peerId, int limit) throws SQLException {
        return new ArrayList<>(findHistoryRowsPrefix(localId, peerId, limit).stream()
                .map(row -> Objects.requireNonNull(row).message()).toList());
    }

    List<HistoryRow> findHistoryRows(String localId, String peerId, int limit, int offset) throws SQLException {
        if (limit < 1 || limit > 500 || offset < 0)
            throw new IllegalArgumentException("Invalid history page");
        return readHistory(localId, peerId, limit, offset);
    }

    List<HistoryRow> findHistoryRowsPrefix(String localId, String peerId, int limit) throws SQLException {
        if (limit < 1)
            throw new IllegalArgumentException("Invalid history prefix");
        return readHistory(localId, peerId, limit, 0);
    }

    private List<HistoryRow> readHistory(String localId, String peerId, int limit, int offset) throws SQLException {
        try (Connection connection = databaseManager.getConnection()) {
            return readHistory(connection, localId, peerId, limit, offset);
        }
    }

    HistorySlice findHistoryWindow(String localId, String peerId, int limit, String anchor, String fallback,
            int newerCount)
            throws SQLException {
        if (limit < 1 || limit > 499 || newerCount < 0 || newerCount >= limit)
            throw new IllegalArgumentException("Invalid history window");
        try (Connection connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                Optional<HistoryAnchor> position = anchor == null ? Optional.empty()
                        : findHistoryAnchor(connection, localId, peerId, anchor);
                boolean anchorFound = anchor == null || position.isPresent();
                if (position.isEmpty() && anchor != null && fallback != null)
                    position = findHistoryAnchor(connection, localId, peerId, fallback);
                boolean newer = false;
                List<HistoryRow> rows;
                if (position.isPresent()) {
                    HistoryAnchor key = position.orElseThrow();
                    rows = readHistory(connection, localId, peerId, newerCount + 1, 0, key, true);
                    newer = rows.size() > newerCount;
                    if (newer)
                        rows.removeLast();
                    Collections.reverse(rows);
                    rows.addAll(readHistory(connection, localId, peerId, limit + 1 - rows.size(), 0, key, false));
                } else {
                    rows = readHistory(connection, localId, peerId, limit + 1, 0);
                }
                boolean older = rows.size() > limit;
                HistorySlice slice = new HistorySlice(rows.subList(0, Math.min(rows.size(), limit)), older, newer,
                        anchorFound);
                connection.commit();
                return slice;
            } catch (SQLException | RuntimeException failure) {
                connection.rollback();
                throw failure;
            }
        }
    }

    private record HistoryAnchor(long createdAt, long sequence) {
    }

    private Optional<HistoryAnchor> findHistoryAnchor(Connection connection, String localId, String peerId,
            String messageId) throws SQLException {
        String sql = """
                SELECT created_at,rowid FROM messages WHERE message_id=?
                    AND (control=0 OR attachment_metadata IS NOT NULL)
                    AND (local_payload IS NOT NULL OR attachment_metadata IS NOT NULL) AND status<>'DELETED'
                    AND ((source_id=? AND destination_id=?) OR (source_id=? AND destination_id=?))
                """;
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, messageId);
            query.setString(2, localId);
            query.setString(3, peerId);
            query.setString(4, peerId);
            query.setString(5, localId);
            try (var result = query.executeQuery()) {
                return result.next()
                        ? Optional.<HistoryAnchor>of(new HistoryAnchor(result.getLong(1), result.getLong(2)))
                        : Optional.empty();
            }
        }
    }

    Optional<HistoryRow> findLatestEditableMessage(String localId, String peerId) throws SQLException {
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

    List<HistoryRow> findHistoryReferences(String localId, String peerId, Set<String> ids) throws SQLException {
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
        return readHistory(connection, localId, peerId, limit, offset, null, false);
    }

    private List<HistoryRow> readHistory(Connection connection, String localId, String peerId, int limit, int offset,
            HistoryAnchor anchor, boolean newer) throws SQLException {
        var event = SQLiteOperationEvent.start("HistoryStorage.readHistory");
        try {
            String boundary = anchor == null ? ""
                    : newer ? "AND (created_at,rowid)>(?,?)"
                            : "AND (created_at,rowid)<=(?,?)";
            String direction = newer ? "ASC" : "DESC";
            String sql = """
                    WITH history_page AS (
                        SELECT rowid AS sequence FROM messages
                        WHERE (control=0 OR attachment_metadata IS NOT NULL)
                            AND (local_payload IS NOT NULL OR attachment_metadata IS NOT NULL) AND status<>'DELETED'
                            AND ((source_id=? AND destination_id=?) OR (source_id=? AND destination_id=?))
                        %s
                        ORDER BY created_at %s,rowid %s LIMIT ? OFFSET ?
                    )
                    SELECT %s FROM history_page page CROSS JOIN messages m ON m.rowid=page.sequence
                    %s
                    ORDER BY m.created_at %s,m.rowid %s
                    """.formatted(boundary, direction, direction, HISTORY_COLUMNS, HISTORY_JOINS, direction, direction);

            List<HistoryRow> messages = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, localId);
                statement.setString(2, peerId);
                statement.setString(3, peerId);
                statement.setString(4, localId);
                int index = 5;
                if (anchor != null) {
                    statement.setLong(index++, anchor.createdAt());
                    statement.setLong(index++, anchor.sequence());
                }
                statement.setInt(index++, limit);
                statement.setInt(index, offset);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next())
                        messages.add(mapHistoryRow(result));
                }
            }
            return messages;
        } finally {
            event.commit();
        }
    }

    OptionalInt historyOffset(String localId, String peerId, String messageId) throws SQLException {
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
}
