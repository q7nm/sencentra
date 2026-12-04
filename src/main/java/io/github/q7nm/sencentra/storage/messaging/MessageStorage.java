package io.github.q7nm.sencentra.storage.messaging;

import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.messaging.model.HistorySearchPage;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.config.NetworkLimits;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public class MessageStorage {

    static final int MAX_PENDING_DELETIONS = 4096;
    static final int MAX_PENDING_DELETIONS_PER_PEER = 256;
    private final DatabaseManager databaseManager;
    private final OutboxStorage outboxStorage;
    private final ConversationStorage conversationStorage;
    private final HistoryStorage historyStorage;
    private final FileOfferStorage fileOfferStorage;

    public MessageStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
        this.outboxStorage = new OutboxStorage(databaseManager);
        this.conversationStorage = new ConversationStorage(databaseManager);
        this.historyStorage = new HistoryStorage(databaseManager);
        this.fileOfferStorage = new FileOfferStorage(databaseManager);
    }

    public void saveMessage(Message message) throws SQLException {
        try (Connection connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                saveMessage(connection, message);
                if (!message.control() && !message.deleted())
                    ConversationStorage.unarchiveOnMessage(connection, message);
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    public void saveOutgoingAndMarkRead(Message message, boolean receipt) throws SQLException {
        if (message.control() || message.unread() || !"QUEUED".equals(message.status())
                || message.sourceId().equals(message.destinationId()))
            throw new IllegalArgumentException("Expected new outgoing text");
        try (Connection connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                saveMessage(connection, message);
                ConversationStorage.unarchiveOnMessage(connection, message);
                try (var statement = connection.prepareStatement("""
                        UPDATE messages SET unread=0,read_receipt_pending=?
                        WHERE source_id=? AND destination_id=? AND status='RECEIVED'
                          AND (control=0 OR attachment_metadata IS NOT NULL) AND unread=1
                        """)) {
                    statement.setInt(1, receipt ? 1 : 0);
                    statement.setString(2, message.destinationId());
                    statement.setString(3, message.sourceId());
                    statement.executeUpdate();
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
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

            statement.setString(1, message.messageId());
            statement.setString(2, message.sourceId());
            statement.setString(3, message.destinationId());
            statement.setBytes(4, message.encryptedPayload());
            statement.setBytes(5, message.localPayload());
            statement.setLong(6, message.createdAt());
            statement.setString(7, message.status());
            statement.setInt(8, message.unread() ? 1 : 0);
            statement.setInt(9, message.control() ? 1 : 0);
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

    public record FileOfferRow(String transferId, String sourceId, String destinationId,
            FileOffer.State state, long sourceRevision, long destinationRevision,
            boolean sourcePaused, boolean destinationPaused, boolean delivered) {
        public boolean paused() {
            return sourcePaused || destinationPaused;
        }
    }

    public static final long FILE_OFFER_TTL = TimeUnit.DAYS.toMillis(7);
    public static final long FILE_IDLE_TTL = TimeUnit.DAYS.toMillis(30);
    public static final long FILE_TERMINAL_TTL = TimeUnit.DAYS.toMillis(30);

    public boolean recordFileOffer(Message message) throws SQLException {
        return fileOfferStorage.recordFileOffer(message);
    }

    public boolean recordFileOffer(Message message, long manifestCreatedAt) throws SQLException {
        return fileOfferStorage.recordFileOffer(message, manifestCreatedAt);
    }

    public boolean recordFileOffer(Message message, long manifestCreatedAt, byte[] attachmentMetadata)
            throws SQLException {
        return fileOfferStorage.recordFileOffer(message, manifestCreatedAt, attachmentMetadata);
    }

    public boolean recordFileDecision(Message decision, String transferId, boolean accepted)
            throws SQLException {
        return fileOfferStorage.recordFileDecision(decision, transferId, accepted);
    }

    public boolean recordFileLifecycle(Message message, String id,
            FileControl.Type type, long revision) throws SQLException {
        return fileOfferStorage.recordFileLifecycle(message, id, type, revision);
    }

    public boolean recordFileLifecycle(Message message, String id,
            FileControl.Type type, long revision,
            boolean eraseLocalMessage) throws SQLException {
        return fileOfferStorage.recordFileLifecycle(message, id, type, revision, eraseLocalMessage);
    }

    public boolean recordFileCompletion(Message completion, String id, int chunkCount) throws SQLException {
        return fileOfferStorage.recordFileCompletion(completion, id, chunkCount);
    }

    public int expireFileOffers(String localId, long now) throws SQLException {
        return fileOfferStorage.expireFileOffers(localId, now);
    }

    public int retireTerminalAttachmentKeys(String localId, long now) throws SQLException {
        return fileOfferStorage.retireTerminalAttachmentKeys(localId, now);
    }

    public int pruneTerminalFileOffers(String localId, long now) throws SQLException {
        return fileOfferStorage.pruneTerminalFileOffers(localId, now);
    }

    public Optional<FileOfferRow> findFileOffer(String transferId) throws SQLException {
        return fileOfferStorage.findFileOffer(transferId);
    }

    public List<FileOfferRow> findFileOffers(String localId, boolean pendingIncoming, int limit, int offset)
            throws SQLException {
        return fileOfferStorage.findFileOffers(localId, pendingIncoming, limit, offset);
    }

    public record AttachmentRow(byte[] metadata, String sourceId, String destinationId,
            String state, boolean delivered, boolean sourcePaused, boolean destinationPaused,
            String spoolState, boolean exported, int prefix, int selectiveCount, int selectiveLast,
            long receivedBytes) {
        public AttachmentRow {
            metadata = metadata.clone();
        }

        @Override
        public byte[] metadata() {
            return metadata.clone();
        }

        public boolean paused() {
            return sourcePaused || destinationPaused;
        }

        public long confirmedBytes(FileManifest manifest, boolean outgoing) {
            if (!manifest.sourceId().equals(sourceId) || !manifest.destinationId().equals(destinationId))
                throw new IllegalArgumentException("Invalid attachment participants");
            if (delivered)
                return manifest.size();
            if (!"ACCEPTED".equals(state))
                return 0;
            if (!outgoing) {
                if (receivedBytes < 0 || receivedBytes > manifest.size())
                    throw new IllegalStateException("Invalid received byte count");
                return receivedBytes;
            }
            int chunks = manifest.chunkCount();
            int chunkBytes = FileManifest.CHUNK_BYTES;
            if (prefix < 0 || prefix > chunks || selectiveCount < 0 || selectiveCount > chunks - prefix
                    || (selectiveCount == 0 && selectiveLast != -1)
                    || (selectiveCount > 0 && (selectiveLast < prefix || selectiveLast >= chunks)))
                throw new IllegalStateException("Invalid selective file progress");
            long bytes = Math.min(manifest.size(), (long) prefix * chunkBytes) + (long) selectiveCount * chunkBytes;
            if (selectiveCount > 0 && selectiveLast == chunks - 1)
                bytes -= chunkBytes - manifest.plaintextBytes(selectiveLast);
            if (bytes > manifest.size())
                throw new IllegalStateException("Invalid confirmed byte count");
            return bytes;
        }
    }

    public record HistoryRow(Message message, Optional<Edit> edit, Optional<AttachmentRow> attachment) {
    }

    public Optional<AttachmentRow> findAttachment(String messageId) throws SQLException {
        return historyStorage.findAttachment(messageId);
    }

    public Optional<Message> findMessageById(String messageId)
            throws SQLException {
        return historyStorage.findMessageById(messageId);
    }

    public List<Message> findAllMessages(int limit) throws SQLException {
        return historyStorage.findAllMessages(limit);
    }

    public record SearchRow(String messageId, String sourceId, String destinationId,
            long createdAt, String status, byte[] payload, byte[] attachment,
            long revision, byte[] edit) {
    }

    @FunctionalInterface
    public interface ExportVisitor {
        void accept(SearchRow row) throws Exception;
    }

    public void visitExportRows(String localId, String peerId, ExportVisitor visitor) throws Exception {
        historyStorage.visitExportRows(localId, peerId, visitor);
    }

    public List<SearchRow> findSearchRows(String localId, String peerId,
            HistorySearchPage.Cursor before, int limit)
            throws SQLException {
        return historyStorage.findSearchRows(localId, peerId, before, limit);
    }

    public List<Message> findMessagesWithPeer(String localId, String peerId,
            int limit, int offset) throws SQLException {
        return historyStorage.findMessagesWithPeer(localId, peerId, limit, offset);
    }

    public List<Message> findMessagesWithPeerPrefix(String localId, String peerId, int limit) throws SQLException {
        return historyStorage.findMessagesWithPeerPrefix(localId, peerId, limit);
    }

    public List<HistoryRow> findHistoryRows(String localId, String peerId, int limit, int offset) throws SQLException {
        return historyStorage.findHistoryRows(localId, peerId, limit, offset);
    }

    public List<HistoryRow> findHistoryRowsPrefix(String localId, String peerId, int limit) throws SQLException {
        return historyStorage.findHistoryRowsPrefix(localId, peerId, limit);
    }

    public record HistorySlice(List<HistoryRow> rows, boolean older, boolean newer, boolean anchorFound) {
        public HistorySlice {
            rows = List.copyOf(rows);
        }
    }

    public HistorySlice findHistoryWindow(String localId, String peerId, int limit, String anchor, String fallback,
            int newerCount)
            throws SQLException {
        return historyStorage.findHistoryWindow(localId, peerId, limit, anchor, fallback, newerCount);
    }

    public Optional<HistoryRow> findLatestEditableMessage(String localId, String peerId) throws SQLException {
        return historyStorage.findLatestEditableMessage(localId, peerId);
    }

    public List<HistoryRow> findHistoryReferences(String localId, String peerId, Set<String> ids) throws SQLException {
        return historyStorage.findHistoryReferences(localId, peerId, ids);
    }

    public OptionalInt historyOffset(String localId, String peerId, String messageId) throws SQLException {
        return historyStorage.historyOffset(localId, peerId, messageId);
    }

    public enum ConversationState {
        NORMAL, PINNED, ARCHIVED
    }

    public ConversationState conversationState(String peer) throws SQLException {
        return conversationStorage.conversationState(peer);
    }

    public void setConversationState(String localId, String peer, ConversationState state) throws SQLException {
        conversationStorage.setConversationState(localId, peer, state);
    }

    public long archivedUnreadCount(String localId) throws SQLException {
        return conversationStorage.archivedUnreadCount(localId);
    }

    public List<ConversationRow> findConversations(String localId, int limit, int offset) throws SQLException {
        return conversationStorage.findConversations(localId, limit, offset);
    }

    public List<ConversationRow> findConversations(String localId, int limit, int offset, boolean archived)
            throws SQLException {
        return conversationStorage.findConversations(localId, limit, offset, archived);
    }

    public List<ConversationRow> searchConversations(String localId, String query, int limit, int offset)
            throws SQLException {
        return conversationStorage.searchConversations(localId, query, limit, offset);
    }

    public List<ConversationRow> findConversationsPrefix(String localId, int limit, boolean archived)
            throws SQLException {
        return conversationStorage.findConversationsPrefix(localId, limit, archived);
    }

    public List<ConversationRow> findConversationsPrefix(String localId, int limit, boolean archived,
            Set<String> priority) throws SQLException {
        return conversationStorage.findConversationsPrefix(localId, limit, archived, priority);
    }

    public int markRead(String localId, String peerId, List<String> messageIds) throws SQLException {
        return markRead(localId, peerId, messageIds, true);
    }

    public int markRead(String localId, String peerId, List<String> messageIds, boolean receipt)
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

    public int markConversationRead(String localId, String peerId) throws SQLException {
        return markConversationRead(localId, peerId, true);
    }

    public int markConversationRead(String localId, String peerId, boolean receipt) throws SQLException {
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

    public List<Message> pendingControls(String localId, String peerId) throws SQLException {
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
                    result.add(mapMessage(rows));
            }
        }
        if (result.size() > 1000)
            throw new SQLException("Pending control limit exceeded");
        return result;
    }

    public void discardPendingReads(String localId, String peerId, List<String> controls) throws SQLException {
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

    public record PendingRead(String messageId, String peerId) {
    }

    public Optional<PendingRead> findPendingRead(String localId) throws SQLException {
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

    public boolean queueReadReceipt(String originalId, Message receipt) throws SQLException {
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
                saveMessage(connection, receipt);
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public boolean importReadReceipt(Message receipt, String originalId) throws SQLException {
        if (!receipt.control() || !"RECEIVED".equals(receipt.status())) {
            throw new IllegalArgumentException("Invalid received read receipt");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!saveMessageIfAbsent(connection, receipt)) {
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

    public record Edit(long revision, byte[] localPayload) {
        public Edit {
            localPayload = localPayload.clone();
        }

        @Override
        public byte[] localPayload() {
            return localPayload.clone();
        }
    }

    public long findEditRevision(String messageId) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var query = connection.prepareStatement("SELECT revision FROM message_edits WHERE message_id=?")) {
            query.setString(1, messageId);
            try (var result = query.executeQuery()) {
                return result.next() ? result.getLong(1) : 0;
            }
        }
    }

    public Optional<Edit> findEdit(String messageId) throws SQLException {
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

    public boolean queueEdit(String originalId, long revision, byte[] localEdit, Message control)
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
                saveMessage(connection, control, originalId);
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public boolean importEdit(Message control, String originalId, long revision, byte[] localEdit)
            throws SQLException {
        if (!control.control() || !"RECEIVED".equals(control.status()) || revision <= 0) {
            throw new IllegalArgumentException("Invalid received edit");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!saveMessageIfAbsent(connection, control)) {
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
                        || (originalStatus == null && hasPendingDeletion(connection, originalId,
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

    public record ConversationRow(String peerId, String label, HistoryRow lastHistory,
            long unreadCount, boolean pinned, boolean archived) {
        public Message lastMessage() {
            return lastHistory.message();
        }
    }

    public boolean retryExpiredText(String local, String peer, String id) throws SQLException {
        return outboxStorage.retryExpiredText(local, peer, id);
    }

    public Optional<Message> findNextPending(String sourceId, long now)
            throws SQLException {
        return outboxStorage.findNextPending(sourceId, now);
    }

    public Optional<Message> findNextPending(String sourceId, long now,
            Set<String> excludedRecipients) throws SQLException {
        return outboxStorage.findNextPending(sourceId, now, excludedRecipients);
    }

    public void wakePendingRecipients(String sourceId, Set<String> recipients, long now) throws SQLException {
        outboxStorage.wakePendingRecipients(sourceId, recipients, now);
    }

    public boolean reserveAttempt(String messageId, long now, long retryAt)
            throws SQLException {
        return outboxStorage.reserveAttempt(messageId, now, retryAt);
    }

    public boolean recordTransmission(String messageId, byte[] ciphertext, long retryAt)
            throws SQLException {
        return outboxStorage.recordTransmission(messageId, ciphertext, retryAt);
    }

    public boolean markSent(String messageId) throws SQLException {
        return outboxStorage.markSent(messageId);
    }

    public void deferAttempt(String messageId, long retryAt) throws SQLException {
        outboxStorage.deferAttempt(messageId, retryAt);
    }

    public boolean wakeResumedOutgoing(String transferId, String localId, String peerId, long revision)
            throws SQLException {
        return fileOfferStorage.wakeResumedOutgoing(transferId, localId, peerId, revision);
    }

    public boolean markDelivered(String messageId) throws SQLException {
        return outboxStorage.markDelivered(messageId);
    }

    public boolean markOfflineDelivered(String messageId, String senderId, String recipientId,
            String relayId, String reservationId) throws SQLException {
        return outboxStorage.markOfflineDelivered(messageId, senderId, recipientId, relayId, reservationId);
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

    public boolean removeDeliveredFileCopy(String localId, String transferId) throws SQLException {
        return fileOfferStorage.removeDeliveredFileCopy(localId, transferId);
    }

    public List<String> activeConversationFiles(String localId, String peer) throws SQLException {
        return fileOfferStorage.activeConversationFiles(localId, peer);
    }

    static void bindConversation(PreparedStatement q, String local, String peer) throws SQLException {
        q.setString(1, local);
        q.setString(2, peer);
        q.setString(3, peer);
        q.setString(4, local);
    }

    public int clearConversation(String localId, String peer, List<String> discardControls) throws SQLException {
        String pair = "((source_id=? AND destination_id=?) OR (source_id=? AND destination_id=?))";
        try (var c = databaseManager.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (var q = c.prepareStatement("SELECT 1 FROM file_offers WHERE " + pair +
                        " AND delivered=0 AND state IN ('PENDING','ACCEPTED') LIMIT 1")) {
                    bindConversation(q, localId, peer);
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
                    bindConversation(q, localId, peer);
                    visible = q.executeUpdate();
                }
                for (String table : List.of("file_spools", "file_offers")) {
                    try (var q = c.prepareStatement("DELETE FROM " + table + " WHERE " + pair +
                            " AND transfer_id IN (SELECT message_id FROM messages WHERE status='DELETED' AND file_offer_record=1)")) {
                        bindConversation(q, localId, peer);
                        q.executeUpdate();
                    }
                }
                try (var q = c.prepareStatement(
                        "DELETE FROM message_edits WHERE message_id IN (SELECT message_id FROM messages WHERE "
                                + pair + " AND status='DELETED')")) {
                    bindConversation(q, localId, peer);
                    q.executeUpdate();
                }
                try (var q = c
                        .prepareStatement("UPDATE messages SET attachment_metadata=NULL,attachment_terminal=NULL WHERE "
                                + pair + " AND status='DELETED'")) {
                    bindConversation(q, localId, peer);
                    q.executeUpdate();
                }
                try (var q = c.prepareStatement(
                        "UPDATE messages SET status='DELETED',encrypted_payload=X'',local_payload=NULL,"
                                + "next_attempt_at=0,unread=0,read_receipt_pending=0 WHERE " + pair
                                + " AND control=1 AND file_offer_record=0 AND status NOT IN ('QUEUED','SENT','DELETED')")) {
                    bindConversation(q, localId, peer);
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
                c.commit();
                return visible;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    public boolean deleteLocal(String localId, String peerId, String messageId, Message deletion)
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
                eraseRelatedEdits(connection, messageId);
                if (deletion != null)
                    saveMessage(connection, deletion);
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

    public boolean importVisibleMessage(Message incoming) throws SQLException {
        if (incoming.control() || !"RECEIVED".equals(incoming.status())
                || incoming.encryptedPayload().length == 0) {
            throw new IllegalArgumentException("Invalid incoming visible message");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                boolean deleted = hasPendingDeletion(connection, incoming.messageId(),
                        incoming.sourceId(), incoming.destinationId());
                Message stored = deleted
                        ? new Message(incoming.messageId(), incoming.sourceId(), incoming.destinationId(),
                                new byte[0], null, incoming.createdAt(), "DELETED", false, false)
                        : incoming;
                boolean inserted = saveMessageIfAbsent(connection, stored);
                if (deleted && inserted) {
                    try (var remove = connection.prepareStatement("""
                            DELETE FROM pending_message_deletions
                            WHERE message_id=? AND source_id=? AND destination_id=?
                            """)) {
                        remove.setString(1, incoming.messageId());
                        remove.setString(2, incoming.sourceId());
                        remove.setString(3, incoming.destinationId());
                        remove.executeUpdate();
                    }
                }
                if (inserted && !deleted)
                    ConversationStorage.unarchiveOnMessage(connection, incoming);
                connection.commit();
                return inserted && !deleted;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public boolean importDeletion(Message deletion, String originalId) throws SQLException {
        if (!deletion.control() || !"RECEIVED".equals(deletion.status())) {
            throw new IllegalArgumentException("Invalid received deletion");
        }
        try (var connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!saveMessageIfAbsent(connection, deletion)) {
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
                    eraseRelatedEdits(connection, originalId);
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
                        insert.setInt(4, MAX_PENDING_DELETIONS);
                        insert.setString(5, deletion.sourceId());
                        insert.setInt(6, MAX_PENDING_DELETIONS_PER_PEER);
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

    static Message mapMessage(ResultSet resultSet) throws SQLException {

        return new Message(
                resultSet.getString("message_id"),
                resultSet.getString("source_id"),
                resultSet.getString("destination_id"),
                resultSet.getBytes("encrypted_payload"),
                resultSet.getBytes("local_payload"),
                resultSet.getLong("created_at"),
                resultSet.getString("status"),
                resultSet.getInt("unread") != 0, resultSet.getInt("control") != 0,
                resultSet.getInt("file_visible") != 0);
    }

    public boolean saveMessageIfAbsent(Message message) throws SQLException {
        try (Connection connection = databaseManager.getConnection()) {
            return saveMessageIfAbsent(connection, message);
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

            statement.setString(1, message.messageId());
            statement.setString(2, message.sourceId());
            statement.setString(3, message.destinationId());
            statement.setBytes(4, message.encryptedPayload());
            statement.setBytes(5, message.localPayload());
            statement.setLong(6, message.createdAt());
            statement.setString(7, message.status());
            statement.setInt(8, message.unread() ? 1 : 0);
            statement.setInt(9, message.control() ? 1 : 0);

            return statement.executeUpdate() == 1;
        }
    }
}
