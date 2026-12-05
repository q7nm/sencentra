package io.github.q7nm.sencentra.messaging;

import io.github.q7nm.sencentra.messaging.model.ReceivedFileOffer;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import java.sql.SQLException;
import java.util.UUID;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.Objects;

final class MessageOperations {

    private final NodeIdentity identity;
    private final MessageStorage messageStorage;
    private final HistoryEncryptionService historyEncryptionService;
    private final ConversationHistory conversationHistory;
    private final FileMessaging fileMessaging;
    private final MessagingPrivacy messagingPrivacy;
    private final Runnable conversationsChanged;
    private final Runnable fileOffersChanged;

    private volatile Consumer<ReceivedFileOffer> incomingFileHandler = file -> {
    };

    MessageOperations(NodeIdentity identity, MessageStorage messageStorage,
            HistoryEncryptionService historyEncryptionService, ConversationHistory conversationHistory,
            FileMessaging fileMessaging, MessagingPrivacy messagingPrivacy,
            Runnable conversationsChanged, Runnable fileOffersChanged) {
        this.identity = identity;
        this.messageStorage = messageStorage;
        this.historyEncryptionService = historyEncryptionService;
        this.conversationHistory = conversationHistory;
        this.fileMessaging = fileMessaging;
        this.messagingPrivacy = messagingPrivacy;
        this.conversationsChanged = conversationsChanged;
        this.fileOffersChanged = fileOffersChanged;
    }

    void setIncomingFileHandler(Consumer<ReceivedFileOffer> handler) {
        incomingFileHandler = Objects.requireNonNull(handler);
    }

    String enqueueMessage(String destinationId, String text, String replyToMessageId,
            boolean markEarlierRead) throws Exception {
        if (destinationId == null || !NodeIdentity.isCanonicalId(destinationId)
                || identity.nodeId().equals(destinationId)) {
            throw new IllegalArgumentException("Invalid destination ID");
        }
        return enqueueContent(destinationId, new MessageContent(text, replyToMessageId), markEarlierRead);
    }

    String enqueueContent(String destinationId, MessageContent content) throws Exception {
        return enqueueContent(destinationId, content, false);
    }

    private String enqueueContent(String destinationId, MessageContent content, boolean markEarlierRead)
            throws Exception {
        conversationHistory.validateConversationPeer(destinationId);
        conversationHistory.validateReplyTarget(destinationId, content.replyToMessageId());

        String messageId = UUID.randomUUID().toString();
        long createdAt = System.currentTimeMillis();
        byte[] plaintext = content.encode();
        byte[] localPayload = null;

        try {
            localPayload = historyEncryptionService.encrypt(
                    plaintext, messageId, identity.nodeId(), destinationId);
            var message = new Message(messageId, identity.nodeId(), destinationId,
                    new byte[0], localPayload, createdAt, "QUEUED");
            if (markEarlierRead)
                messageStorage.saveOutgoingAndMarkRead(message, messagingPrivacy.readAllowed(destinationId));
            else
                messageStorage.saveMessage(message);
            conversationsChanged.run();
            return messageId;
        } finally {
            Arrays.fill(plaintext, (byte) 0);
            if (localPayload != null)
                Arrays.fill(localPayload, (byte) 0);
        }
    }

    ConversationMessage messageForCopy(String peer, String id) throws Exception {
        conversationHistory.validateConversationPeer(peer);
        var original = messageStorage.findMessageById(id)
                .orElseThrow(() -> new IllegalArgumentException("Message not found"));
        boolean belongs = identity.nodeId().equals(original.sourceId()) && peer.equals(original.destinationId())
                || identity.nodeId().equals(original.destinationId()) && peer.equals(original.sourceId());
        if (!belongs || !original.visible() || original.deleted())
            throw new IllegalArgumentException("Message not in conversation");
        return conversationHistory.toConversationMessage(original, peer);
    }

    long editMessage(String destinationId, String messageId, String text)
            throws Exception {
        var original = messageStorage.findMessageById(messageId)
                .orElseThrow(() -> new IllegalArgumentException("Edit target not found"));
        if (!original.visible() || !identity.nodeId().equals(original.sourceId())
                || !original.destinationId().equals(destinationId) || original.deleted()
                || (!original.fileOffer() && original.localPayload() == null)) {
            throw new IllegalArgumentException("Only your own messages in this conversation can be edited");
        }

        if (original.fileOffer())
            FileAttachmentMetadata.validateCaption(text);
        long revision = Math.addExact(messageStorage.findEditRevision(messageId), 1);
        String controlId = UUID.randomUUID().toString();
        byte[] plaintext = MessageContent.edit(messageId, revision, text).encode();
        byte[] localControl = null;
        byte[] localEdit = null;
        try {
            localControl = historyEncryptionService.encrypt(plaintext, controlId, identity.nodeId(), destinationId);
            localEdit = historyEncryptionService.encrypt(plaintext, messageId, identity.nodeId(), destinationId);
            var control = new Message(controlId, identity.nodeId(), destinationId, new byte[0],
                    localControl, System.currentTimeMillis(), "QUEUED", false, true);
            if (!messageStorage.queueEdit(messageId, revision, localEdit, control)) {
                throw new IllegalStateException("Message changed while editing");
            }
            conversationsChanged.run();
            return revision;
        } finally {
            Arrays.fill(plaintext, (byte) 0);
            if (localControl != null)
                Arrays.fill(localControl, (byte) 0);
            if (localEdit != null)
                Arrays.fill(localEdit, (byte) 0);
        }
    }

    boolean deleteMessage(String peerId, String messageId, boolean forEveryone)
            throws Exception {
        if (!forEveryone) {
            var active = messageStorage.findFileOffer(messageId).filter(row -> !row.delivered()
                    && (row.state() == FileOffer.State.PENDING
                            || row.state() == FileOffer.State.ACCEPTED));
            if (active.isPresent()) {
                var row = active.get();
                boolean source = identity.nodeId().equals(row.sourceId()) && peerId.equals(row.destinationId());
                boolean destination = identity.nodeId().equals(row.destinationId()) && peerId.equals(row.sourceId());
                if (!source && !destination)
                    throw new SecurityException("Foreign attachment");
                long revision = Math.incrementExact(source ? row.sourceRevision() : row.destinationRevision());
                String controlId = UUID.randomUUID().toString();
                try (var control = FileControl.lifecycle(FileControl.Type.CANCEL, messageId, revision)) {
                    byte[] plain = control.encode();
                    byte[] sealed = null;
                    try {
                        control.validateFor(controlId, identity.nodeId(), peerId);
                        sealed = historyEncryptionService.encrypt(plain, controlId, identity.nodeId(), peerId);
                        var queued = new Message(controlId, identity.nodeId(), peerId, new byte[0], sealed,
                                System.currentTimeMillis(), "QUEUED", false, true);
                        boolean changed = messageStorage.recordFileLifecycle(queued, messageId, FileControl.Type.CANCEL,
                                revision, true);
                        if (changed) {
                            conversationsChanged.run();
                            fileOffersChanged.run();
                        }
                        return changed;
                    } finally {
                        Arrays.fill(plain, (byte) 0);
                        if (sealed != null)
                            Arrays.fill(sealed, (byte) 0);
                    }
                }
            }
        }
        Message deletion = null;
        byte[] plaintext = null;
        byte[] local = null;
        try {
            if (forEveryone) {
                String controlId = UUID.randomUUID().toString();
                plaintext = MessageContent.delete(messageId).encode();
                local = historyEncryptionService.encrypt(plaintext, controlId, identity.nodeId(), peerId);
                deletion = new Message(controlId, identity.nodeId(), peerId, new byte[0],
                        local, System.currentTimeMillis(), "QUEUED", false, true);
            }
            boolean changed = messageStorage.deleteLocal(identity.nodeId(), peerId, messageId, deletion);
            if (changed) {
                conversationsChanged.run();
                fileOffersChanged.run();
            }
            return changed;
        } finally {
            if (plaintext != null)
                Arrays.fill(plaintext, (byte) 0);
            if (local != null)
                Arrays.fill(local, (byte) 0);
        }
    }

    boolean importContent(Message received, MessageContent content, byte[] plaintext)
            throws Exception {
        if (content != null && (!content.isControl() || content.isEdit()))
            messagingPrivacy.requireIncoming(received.sourceId());
        if (content == null) {
            try (var file = FileControl.decode(plaintext)) {
                file.validateFor(received.messageId(), received.sourceId(), received.destinationId());
                if (file.type() == FileControl.Type.OFFER)
                    messagingPrivacy.requireIncoming(received.sourceId());
                boolean inserted = file.type() == FileControl.Type.OFFER
                        ? fileMessaging.recordAttachmentOffer(received, file)
                        : file.type() == FileControl.Type.COMPLETE
                                ? fileMessaging.recordFileCompletion(received, file)
                                : FileControl.isLifecycle(file.type())
                                        ? messageStorage.recordFileLifecycle(received, file.transferId(), file.type(),
                                                file.revision())
                                        : messageStorage.recordFileDecision(received, file.transferId(),
                                                file.type() == FileControl.Type.ACCEPT);
                if (inserted) {
                    fileOffersChanged.run();
                    if (file.type() == FileControl.Type.OFFER) {
                        try {
                            var row = messageStorage.findAttachment(received.messageId());
                            if (row.isPresent() && "PENDING".equals(row.get().state())) {
                                incomingFileHandler
                                        .accept(new ReceivedFileOffer(
                                                received.messageId(), received.sourceId(), file.manifest().fileName(),
                                                file.attachment().caption(),
                                                file.attachment()
                                                        .presentation() == FileAttachmentMetadata.Presentation.PHOTO));
                            }
                        } catch (SQLException | RuntimeException exception) {
                            System.err.println("[sencentra] Incoming file notification unavailable");
                        }
                    }
                }
                return inserted;
            }
        }
        if (content.isReadReceipt()) {
            return messageStorage.importReadReceipt(received, content.readMessageId());
        }
        if (content.isDelete()) {
            boolean changed = messageStorage.importDeletion(received, content.deleteMessageId());
            if (changed)
                fileOffersChanged.run();
            return changed;
        }
        if (!content.isEdit())
            return messageStorage.importVisibleMessage(received);

        if (messageStorage.findMessageById(content.editMessageId())
                .filter(nonnullValue -> Objects.requireNonNull(nonnullValue).fileOffer()).isPresent())
            FileAttachmentMetadata.validateCaption(content.text());
        byte[] localEdit = historyEncryptionService.encrypt(plaintext, content.editMessageId(),
                received.sourceId(), received.destinationId());
        try {
            return messageStorage.importEdit(received, content.editMessageId(), content.revision(), localEdit);
        } finally {
            Arrays.fill(localEdit, (byte) 0);
        }
    }

    boolean isCleanupControl(Message message) throws Exception {
        byte[] sealed = message.localPayload(), plain = null;
        try {
            plain = historyEncryptionService.decrypt(sealed, message.messageId(), message.sourceId(),
                    message.destinationId());
            if (FileControl.matches(plain)) {
                try (var control = FileControl.decode(plain)) {
                    return control.type() == FileControl.Type.CANCEL;
                }
            }
            return MessageContent.decode(plain).isDelete();
        } finally {
            if (sealed != null)
                Arrays.fill(sealed, (byte) 0);
            if (plain != null)
                Arrays.fill(plain, (byte) 0);
        }
    }
}
