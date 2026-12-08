package io.github.q7nm.sencentra.storage.messaging;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import io.github.q7nm.sencentra.messaging.model.HistorySearchPage;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageRows.FileOfferRow;
import io.github.q7nm.sencentra.storage.messaging.MessageRows.AttachmentRow;
import io.github.q7nm.sencentra.storage.messaging.MessageRows.HistoryRow;
import io.github.q7nm.sencentra.storage.messaging.MessageRows.SearchRow;
import io.github.q7nm.sencentra.storage.messaging.MessageRows.ExportVisitor;
import io.github.q7nm.sencentra.storage.messaging.MessageRows.HistorySlice;
import io.github.q7nm.sencentra.storage.messaging.MessageRows.ConversationState;
import io.github.q7nm.sencentra.storage.messaging.MessageRows.PendingRead;
import io.github.q7nm.sencentra.storage.messaging.MessageRows.Edit;
import io.github.q7nm.sencentra.storage.messaging.MessageRows.ConversationRow;

public class MessageStorage {

    private final DatabaseManager databaseManager;
    private final OutboxStorage outboxStorage;
    private final ConversationStorage conversationStorage;
    private final HistoryStorage historyStorage;
    private final FileOfferStorage fileOfferStorage;
    private final ReadReceiptStorage readReceiptStorage;
    private final MessageEditStorage messageEditStorage;
    private final MessageDeletionStorage messageDeletionStorage;

    public MessageStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
        this.outboxStorage = new OutboxStorage(databaseManager);
        this.conversationStorage = new ConversationStorage(databaseManager);
        this.historyStorage = new HistoryStorage(databaseManager);
        this.fileOfferStorage = new FileOfferStorage(databaseManager);
        this.readReceiptStorage = new ReadReceiptStorage(databaseManager);
        this.messageEditStorage = new MessageEditStorage(databaseManager);
        this.messageDeletionStorage = new MessageDeletionStorage(databaseManager);
    }

    public void saveMessage(Message message) throws SQLException {
        try (Connection connection = databaseManager.getConnection()) {
            connection.setAutoCommit(false);
            try {
                MessageSql.saveMessage(connection, message);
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
                MessageSql.saveMessage(connection, message);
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




    public static final long FILE_OFFER_TTL = FileOfferStorage.FILE_OFFER_TTL;
    public static final long FILE_IDLE_TTL = FileOfferStorage.FILE_IDLE_TTL;
    public static final long FILE_TERMINAL_TTL = FileOfferStorage.FILE_TERMINAL_TTL;

    public boolean recordFileOffer(Message message, long manifestCreatedAt, byte[] attachmentMetadata)
            throws SQLException {
        return fileOfferStorage.recordFileOffer(message, manifestCreatedAt, attachmentMetadata);
    }

    public boolean recordFileDecision(Message decision, String transferId, boolean accepted) throws SQLException {
        return fileOfferStorage.recordFileDecision(decision, transferId, accepted);
    }

    public boolean recordFileLifecycle(Message message, String id, FileControl.Type type, long revision)
            throws SQLException {
        return fileOfferStorage.recordFileLifecycle(message, id, type, revision);
    }

    public boolean recordFileLifecycle(Message message, String id, FileControl.Type type, long revision,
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



    public Optional<AttachmentRow> findAttachment(String messageId) throws SQLException {
        return historyStorage.findAttachment(messageId);
    }

    public Optional<Message> findMessageById(String messageId) throws SQLException {
        return historyStorage.findMessageById(messageId);
    }



    public void visitExportRows(String localId, String peerId, ExportVisitor visitor) throws Exception {
        historyStorage.visitExportRows(localId, peerId, visitor);
    }

    public List<SearchRow> findSearchRows(String localId, String peerId, HistorySearchPage.Cursor before, int limit)
            throws SQLException {
        return historyStorage.findSearchRows(localId, peerId, before, limit);
    }

    public List<HistoryRow> findHistoryRows(String localId, String peerId, int limit, int offset) throws SQLException {
        return historyStorage.findHistoryRows(localId, peerId, limit, offset);
    }

    public List<HistoryRow> findHistoryRowsPrefix(String localId, String peerId, int limit) throws SQLException {
        return historyStorage.findHistoryRowsPrefix(localId, peerId, limit);
    }


    public HistorySlice findHistoryWindow(String localId, String peerId, int limit, String anchor, String fallback,
            int newerCount) throws SQLException {
        return historyStorage.findHistoryWindow(localId, peerId, limit, anchor, fallback, newerCount);
    }

    public Optional<HistoryRow> findLatestEditableMessage(String localId, String peerId) throws SQLException {
        return historyStorage.findLatestEditableMessage(localId, peerId);
    }

    public List<HistoryRow> findHistoryReferences(String localId, String peerId, Set<String> ids) throws SQLException {
        return historyStorage.findHistoryReferences(localId, peerId, ids);
    }

    public boolean hasHistoryMessage(String localId, String peerId, String messageId) throws SQLException {
        return historyStorage.hasHistoryMessage(localId, peerId, messageId);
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

    public int markRead(String localId, String peerId, List<String> messageIds, boolean receipt) throws SQLException {
        return readReceiptStorage.markRead(localId, peerId, messageIds, receipt);
    }

    public int markConversationRead(String localId, String peerId, boolean receipt) throws SQLException {
        return readReceiptStorage.markConversationRead(localId, peerId, receipt);
    }

    public List<Message> pendingControls(String localId, String peerId) throws SQLException {
        return readReceiptStorage.pendingControls(localId, peerId);
    }

    public void discardPendingReads(String localId, String peerId, List<String> controls) throws SQLException {
        readReceiptStorage.discardPendingReads(localId, peerId, controls);
    }


    public Optional<PendingRead> findPendingRead(String localId) throws SQLException {
        return readReceiptStorage.findPendingRead(localId);
    }

    public boolean queueReadReceipt(String originalId, Message receipt) throws SQLException {
        return readReceiptStorage.queueReadReceipt(originalId, receipt);
    }

    public boolean importReadReceipt(Message receipt, String originalId) throws SQLException {
        return readReceiptStorage.importReadReceipt(receipt, originalId);
    }


    public long findEditRevision(String messageId) throws SQLException {
        return messageEditStorage.findEditRevision(messageId);
    }

    public Optional<Edit> findEdit(String messageId) throws SQLException {
        return messageEditStorage.findEdit(messageId);
    }

    public boolean queueEdit(String originalId, long revision, byte[] localEdit, Message control) throws SQLException {
        return messageEditStorage.queueEdit(originalId, revision, localEdit, control);
    }

    public boolean importEdit(Message control, String originalId, long revision, byte[] localEdit) throws SQLException {
        return messageEditStorage.importEdit(control, originalId, revision, localEdit);
    }


    public boolean retryExpiredText(String local, String peer, String id) throws SQLException {
        return outboxStorage.retryExpiredText(local, peer, id);
    }

    public Optional<Message> findNextPending(String sourceId, long now, Set<String> excludedRecipients)
            throws SQLException {
        return outboxStorage.findNextPending(sourceId, now, excludedRecipients);
    }

    public void wakePendingRecipients(String sourceId, Set<String> recipients, long now) throws SQLException {
        outboxStorage.wakePendingRecipients(sourceId, recipients, now);
    }

    public boolean reserveAttempt(String messageId, long now, long retryAt) throws SQLException {
        return outboxStorage.reserveAttempt(messageId, now, retryAt);
    }

    public boolean recordTransmission(String messageId, byte[] ciphertext, long retryAt) throws SQLException {
        return outboxStorage.recordTransmission(messageId, ciphertext, retryAt);
    }

    public boolean expediteTransmission(String messageId, String sourceId, String destinationId, byte[] ciphertext,
            long expectedRetryAt, long now) throws SQLException {
        return outboxStorage.expediteTransmission(messageId, sourceId, destinationId, ciphertext, expectedRetryAt, now);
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

    public boolean markOfflineDelivered(String messageId, String senderId, String recipientId, String relayId,
            String reservationId) throws SQLException {
        return outboxStorage.markOfflineDelivered(messageId, senderId, recipientId, relayId, reservationId);
    }

    public boolean removeDeliveredFileCopy(String localId, String transferId) throws SQLException {
        return fileOfferStorage.removeDeliveredFileCopy(localId, transferId);
    }

    public List<String> activeConversationFiles(String localId, String peer) throws SQLException {
        return fileOfferStorage.activeConversationFiles(localId, peer);
    }


    public int clearConversation(String localId, String peer, List<String> discardControls) throws SQLException {
        return messageDeletionStorage.clearConversation(localId, peer, discardControls);
    }

    public boolean deleteLocal(String localId, String peerId, String messageId, Message deletion) throws SQLException {
        return messageDeletionStorage.deleteLocal(localId, peerId, messageId, deletion);
    }

    public boolean importVisibleMessage(Message incoming) throws SQLException {
        if (incoming.control() || !"RECEIVED".equals(incoming.status()) || incoming.encryptedPayload().length == 0) {
            throw new IllegalArgumentException("Invalid incoming visible message");
        }
        try (var connection = databaseManager.getConnection(); var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                boolean deleted = MessageDeletionStorage.hasPendingDeletion(connection, incoming.messageId(),
                        incoming.sourceId(), incoming.destinationId());
                Message stored = deleted
                        ? new Message(incoming.messageId(), incoming.sourceId(), incoming.destinationId(), new byte[0],
                                null, incoming.createdAt(), "DELETED", false, false)
                        : incoming;
                boolean inserted = MessageSql.saveMessageIfAbsent(connection, stored);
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
                transaction.execute("COMMIT");
                return inserted && !deleted;
            } catch (SQLException | RuntimeException exception) {
                try {
                    transaction.execute("ROLLBACK");
                } catch (SQLException rollback) {
                    exception.addSuppressed(rollback);
                }
                throw exception;
            }
        }
    }

    public boolean importDeletion(Message deletion, String originalId) throws SQLException {
        return messageDeletionStorage.importDeletion(deletion, originalId);
    }



}
