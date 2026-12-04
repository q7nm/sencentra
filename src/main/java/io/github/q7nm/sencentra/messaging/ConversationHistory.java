package io.github.q7nm.sencentra.messaging;

import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.messaging.model.ConversationSummary;
import io.github.q7nm.sencentra.messaging.model.FileAttachment;
import io.github.q7nm.sencentra.messaging.model.HistorySearchPage;
import io.github.q7nm.sencentra.messaging.model.HistoryWindow;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

final class ConversationHistory {

    private final NodeIdentity identity;
    private final MessageStorage messageStorage;
    private final HistoryEncryptionService historyEncryptionService;

    ConversationHistory(NodeIdentity identity, MessageStorage messageStorage,
            HistoryEncryptionService historyEncryptionService) {
        this.identity = identity;
        this.messageStorage = messageStorage;
        this.historyEncryptionService = historyEncryptionService;
    }

    HistoryExport.Result exportHistory(String peerId, Path destination,
            HistoryExport.Format format, boolean confirmPlaintext) throws Exception {
        return new HistoryExport(identity.nodeId(), messageStorage, historyEncryptionService)
                .export(peerId, destination, format, confirmPlaintext);
    }

    HistorySearchPage searchHistory(
            String peerId, String query, int limit,
            HistorySearchPage.Cursor before) throws Exception {
        return new HistorySearch(identity.nodeId(), messageStorage, historyEncryptionService)
                .search(peerId, query, limit, before);
    }

    List<ConversationMessage> getConversationHistory(String peerId, int limit)
            throws Exception {
        return getConversationHistory(peerId, limit, 0);
    }

    List<ConversationMessage> getConversationHistory(String peerId, int limit, int offset)
            throws Exception {
        return toHistory(peerId, messageStorage.findHistoryRows(identity.nodeId(), peerId, limit, offset));
    }

    List<ConversationMessage> getConversationHistoryPrefix(String peerId, int limit) throws Exception {
        return toHistory(peerId, messageStorage.findHistoryRowsPrefix(identity.nodeId(), peerId, limit));
    }

    Optional<ConversationMessage> latestEditableMessage(String peerId) throws Exception {
        validateConversationPeer(peerId);
        var row = messageStorage.findLatestEditableMessage(identity.nodeId(), peerId);
        return row.isPresent() ? Optional.of(toConversationMessage(row.get(), peerId)) : Optional.empty();
    }

    HistoryWindow getHistoryWindow(String peerId, int limit, String anchor, String fallback, int newerCount)
            throws Exception {
        validateConversationPeer(peerId);
        var slice = messageStorage.findHistoryWindow(identity.nodeId(), peerId, limit, anchor, fallback, newerCount);
        List<ConversationMessage> messages = toHistory(peerId, slice.rows());
        Set<String> missing = new HashSet<>();
        for (var message : messages)
            if (message.replyToMessageId() != null)
                missing.add(message.replyToMessageId());
        for (var message : messages)
            missing.remove(message.messageId());
        Map<String, ConversationMessage> references = new HashMap<>();
        for (var row : messageStorage.findHistoryReferences(identity.nodeId(), peerId, missing)) {
            ConversationMessage original = toConversationMessage(row, peerId);
            references.put(original.messageId(), original);
        }
        return new HistoryWindow(messages, references, slice.older(), slice.newer(), slice.anchorFound());
    }

    private List<ConversationMessage> toHistory(String peerId, List<MessageStorage.HistoryRow> storedMessages)
            throws Exception {
        List<ConversationMessage> history = new ArrayList<>();
        for (var row : storedMessages) {
            history.add(toConversationMessage(row, peerId));
        }
        Collections.reverse(history);
        return List.copyOf(history);
    }

    OptionalInt historyOffset(String peerId, String messageId) throws SQLException {
        validateConversationPeer(peerId);
        return messageStorage.historyOffset(identity.nodeId(), peerId, messageId);
    }

    long archivedUnreadCount() throws SQLException {
        return messageStorage.archivedUnreadCount(identity.nodeId());
    }

    List<ConversationSummary> getConversations(int limit, int offset) throws Exception {
        return getConversations(limit, offset, false);
    }

    List<ConversationSummary> getConversations(int limit, int offset, boolean archived) throws Exception {
        return conversationSummaries(messageStorage.findConversations(identity.nodeId(), limit, offset, archived));
    }

    List<ConversationSummary> getConversationsPrefix(int limit, boolean archived) throws Exception {
        return conversationSummaries(messageStorage.findConversationsPrefix(identity.nodeId(), limit, archived));
    }

    List<ConversationSummary> getConversationsPrefix(int limit, boolean archived, Set<String> priority)
            throws Exception {
        return conversationSummaries(
                messageStorage.findConversationsPrefix(identity.nodeId(), limit, archived, priority));
    }

    List<ConversationSummary> searchConversations(String query, int limit, int offset) throws Exception {
        return conversationSummaries(messageStorage.searchConversations(identity.nodeId(), query, limit, offset));
    }

    private List<ConversationSummary> conversationSummaries(List<MessageStorage.ConversationRow> rows)
            throws Exception {
        List<ConversationSummary> conversations = new ArrayList<>();
        for (var row : rows) {
            conversations.add(new ConversationSummary(row.peerId(), row.label(),
                    toConversationMessage(row.lastHistory(), row.peerId()), row.unreadCount(), row.pinned(),
                    row.archived()));
        }
        return List.copyOf(conversations);
    }

    void validateConversationPeer(String peerId) {
        if (peerId == null || !peerId.matches("[0-9a-f]{64}") || identity.nodeId().equals(peerId))
            throw new IllegalArgumentException("Invalid conversation peer");
    }

    ConversationMessage toConversationMessage(Message message, String peerId)
            throws Exception {
        return toConversationMessage(new MessageStorage.HistoryRow(message,
                messageStorage.findEdit(message.messageId()), message.fileOffer()
                        ? messageStorage.findAttachment(message.messageId())
                        : Optional.empty()),
                peerId);
    }

    private ConversationMessage toConversationMessage(MessageStorage.HistoryRow stored, String peerId)
            throws Exception {
        Message message = stored.message();
        if (message.fileOffer())
            return toAttachmentMessage(stored, peerId);
        byte[] localPayload = message.localPayload();
        byte[] plaintext = null;
        try {
            plaintext = historyEncryptionService.decrypt(localPayload,
                    message.messageId(), message.sourceId(), message.destinationId());
            var content = MessageContent.decode(plaintext).validateFor(message.messageId());
            String text = content.text();
            long revision = 0;
            var edit = stored.edit();
            if (edit.isPresent()) {
                byte[] localEdit = edit.get().localPayload();
                byte[] editPlaintext = null;
                try {
                    editPlaintext = historyEncryptionService.decrypt(localEdit, message.messageId(),
                            message.sourceId(), message.destinationId());
                    var edited = MessageContent.decode(editPlaintext);
                    if (!edited.isEdit() || !message.messageId().equals(edited.editMessageId())
                            || edited.revision() != edit.get().revision()) {
                        throw new GeneralSecurityException("Invalid stored message edit");
                    }
                    text = edited.text();
                    revision = edited.revision();
                } finally {
                    if (editPlaintext != null)
                        Arrays.fill(editPlaintext, (byte) 0);
                    Arrays.fill(localEdit, (byte) 0);
                }
            }
            return new ConversationMessage(message.messageId(), peerId, message.sourceId(),
                    text, message.createdAt(), message.status(),
                    identity.nodeId().equals(message.sourceId()), message.unread(),
                    content.replyToMessageId(), revision, null, content.forwarded());
        } finally {
            if (plaintext != null)
                Arrays.fill(plaintext, (byte) 0);
            if (localPayload != null)
                Arrays.fill(localPayload, (byte) 0);
        }
    }

    Optional<FileAttachment> findFileAttachment(String transferId) throws Exception {
        var found = messageStorage.findAttachment(transferId);
        if (found.isEmpty())
            return Optional.empty();
        var row = found.get();
        if (!(identity.nodeId().equals(row.sourceId()) || identity.nodeId().equals(row.destinationId())))
            throw new SecurityException("Foreign attachment");
        byte[] sealed = row.metadata();
        byte[] plain = null;
        try {
            plain = historyEncryptionService.decrypt(sealed, transferId, row.sourceId(), row.destinationId());
            var metadata = FileAttachmentMetadata.decode(plain);
            if (!transferId.equals(metadata.manifest().transferId()))
                throw new GeneralSecurityException("Invalid attachment context");
            return Optional.of(attachmentView(row, metadata));
        } finally {
            Arrays.fill(sealed, (byte) 0);
            if (plain != null)
                Arrays.fill(plain, (byte) 0);
        }
    }

    private FileAttachment attachmentView(MessageStorage.AttachmentRow row, FileAttachmentMetadata metadata)
            throws GeneralSecurityException {
        var manifest = metadata.manifest();
        if (!manifest.sourceId().equals(row.sourceId()) || !manifest.destinationId().equals(row.destinationId()))
            throw new GeneralSecurityException("Invalid attachment participants");
        boolean outgoing = identity.nodeId().equals(manifest.sourceId());
        return new FileAttachment(manifest.transferId(), manifest.fileName(), manifest.mediaType(), manifest.size(),
                row.state(), row.delivered(), outgoing, outgoing ? row.sourcePaused() : row.destinationPaused(),
                outgoing ? row.destinationPaused() : row.sourcePaused(), row.spoolState(),
                row.confirmedBytes(manifest, outgoing), row.exported(), metadata.presentation());
    }

    private ConversationMessage toAttachmentMessage(MessageStorage.HistoryRow stored, String peerId) throws Exception {
        Message message = stored.message();
        var row = stored.attachment().orElseThrow();
        byte[] local = row.metadata();
        byte[] plain = null;
        try {
            plain = historyEncryptionService.decrypt(local, message.messageId(), message.sourceId(),
                    message.destinationId());
            var metadata = FileAttachmentMetadata.decode(plain);
            var manifest = metadata.manifest();
            if (!manifest.transferId().equals(message.messageId()) || !manifest.sourceId().equals(message.sourceId())
                    || !manifest.destinationId().equals(message.destinationId()))
                throw new GeneralSecurityException("Invalid attachment history context");
            String caption = metadata.caption();
            long revision = 0;
            var edit = stored.edit();
            if (edit.isPresent()) {
                byte[] encrypted = edit.get().localPayload();
                byte[] decoded = null;
                try {
                    decoded = historyEncryptionService.decrypt(encrypted, message.messageId(), message.sourceId(),
                            message.destinationId());
                    var content = MessageContent.decode(decoded);
                    if (!content.isEdit() || !message.messageId().equals(content.editMessageId())
                            || content.revision() != edit.get().revision())
                        throw new GeneralSecurityException("Invalid attachment caption edit");
                    FileAttachmentMetadata.validateCaption(content.text());
                    caption = content.text();
                    revision = content.revision();
                } finally {
                    if (decoded != null)
                        Arrays.fill(decoded, (byte) 0);
                    Arrays.fill(encrypted, (byte) 0);
                }
            }
            var attachment = attachmentView(row, metadata);
            return new ConversationMessage(message.messageId(), peerId, message.sourceId(), caption,
                    message.createdAt(), message.status(), identity.nodeId().equals(message.sourceId()),
                    message.unread(),
                    metadata.replyToMessageId(), revision, attachment, metadata.forwarded());
        } finally {
            if (plain != null)
                Arrays.fill(plain, (byte) 0);
            Arrays.fill(local, (byte) 0);
        }
    }

    void validateReplyTarget(String destinationId, String replyToMessageId) throws SQLException {
        if (replyToMessageId != null) {
            var original = messageStorage.findMessageById(replyToMessageId)
                    .orElseThrow(() -> new IllegalArgumentException("Reply target not found"));
            boolean sameConversation = (identity.nodeId().equals(original.sourceId())
                    && destinationId.equals(original.destinationId()))
                    || (destinationId.equals(original.sourceId())
                            && identity.nodeId().equals(original.destinationId()));
            if (!sameConversation || !original.visible() || original.deleted()
                    || (!original.fileOffer() && original.localPayload() == null)) {
                throw new IllegalArgumentException("Reply target is not in this conversation");
            }
        }
    }
}
