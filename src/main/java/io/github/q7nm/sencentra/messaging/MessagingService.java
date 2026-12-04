package io.github.q7nm.sencentra.messaging;

import io.github.q7nm.sencentra.app.privacy.PrivacyService;
import io.github.q7nm.sencentra.messaging.model.ReceivedFileOffer;
import io.github.q7nm.sencentra.messaging.model.HistorySearchPage;

import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.messaging.model.HistoryWindow;
import io.github.q7nm.sencentra.messaging.model.FileAttachment;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.messaging.model.ConversationSummary;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.messaging.model.ReceivedMessage;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.offline.OfflineReceipt;
import io.github.q7nm.sencentra.security.session.SessionKeys;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.Objects;

public class MessagingService {

    private final NodeIdentity identity;
    private final MessageStorage messageStorage;
    private final HistoryEncryptionService historyEncryptionService;
    private final ConversationHistory conversationHistory;
    private final FileMessaging fileMessaging;
    private final MessagingPrivacy messagingPrivacy;
    private final MessageTransport messageTransport;

    private final List<Runnable> conversationListeners = new CopyOnWriteArrayList<>();

    public void setPrivacy(PrivacyService value) {
        messagingPrivacy.setPrivacy(value);
    }

    public synchronized void configurePrivacy(PrivacyService.Preferences next)
            throws Exception {
        messagingPrivacy.configurePrivacy(next);
    }

    public synchronized void blockPeer(String peer, boolean blocked) throws Exception {
        messagingPrivacy.blockPeer(peer, blocked);
    }

    public synchronized boolean allowPendingSend(Message message) throws Exception {
        return messagingPrivacy.allowPendingSend(message);
    }

    private volatile Runnable fileOffersChanged = () -> {
    };
    private volatile Consumer<ReceivedFileOffer> incomingFileHandler = file -> {
    };

    public MessagingService(
            NodeIdentity identity,
            E2ESessionAccess sessionAccess,
            DataRoutingService dataRoutingService,
            PeerStorage peerStorage,
            MessageStorage messageStorage,
            EncryptionService encryptionService,
            HistoryEncryptionService historyEncryptionService,
            MessageSignatureService signatureService,
            ObjectMapper objectMapper) {

        if (identity == null || identity.keyPair() == null
                || sessionAccess == null || dataRoutingService == null
                || peerStorage == null || messageStorage == null
                || encryptionService == null || historyEncryptionService == null
                || signatureService == null || objectMapper == null) {
            throw new IllegalArgumentException("Dependencies must not be null");
        }

        this.identity = identity;
        this.messageStorage = messageStorage;
        this.historyEncryptionService = historyEncryptionService;
        this.conversationHistory = new ConversationHistory(identity, messageStorage, historyEncryptionService);
        this.fileMessaging = new FileMessaging(identity, messageStorage, historyEncryptionService, conversationHistory,
                this::notifyConversationsChanged, this::notifyFileOffersChanged);
        this.messagingPrivacy = new MessagingPrivacy(identity, messageStorage, historyEncryptionService,
                this::notifyConversationsChanged);
        this.messageTransport = new MessageTransport(identity, sessionAccess, dataRoutingService, peerStorage,
                messageStorage, encryptionService, historyEncryptionService, signatureService, objectMapper,
                fileMessaging, this);
    }

    public Runnable subscribeConversations(Runnable listener) {
        conversationListeners.add(Objects.requireNonNull(listener));
        return () -> conversationListeners.remove(listener);
    }

    public void notifyConversationsChanged() {
        for (Runnable listener : conversationListeners) {
            try {
                listener.run();
            } catch (RuntimeException exception) {
                System.err.println("[sencentra] Conversation listener failed: " + exception.getMessage());
            }
        }
    }

    public void setMessageHandler(Consumer<ReceivedMessage> handler) {
        messageTransport.setMessageHandler(handler);
    }

    public void setDeliveryHandler(Consumer<String> handler) {
        messageTransport.setDeliveryHandler(handler);
    }

    public void setIncomingFileHandler(Consumer<ReceivedFileOffer> handler) {
        incomingFileHandler = Objects.requireNonNull(handler);
    }

    public void setFileOffersChanged(Runnable handler) {
        fileOffersChanged = Objects.requireNonNull(handler);
    }

    private void notifyFileOffersChanged() {
        try {
            fileOffersChanged.run();
        } catch (RuntimeException exception) {
            System.err.println("[sencentra] File offer listener failed: " + exception.getMessage());
        }
    }

    public void queueFileOffer(FileManifest manifest, byte[] key) throws Exception {
        queueFileOffer(manifest, key, "", null);
    }

    public synchronized void queueFileOffer(FileManifest manifest, byte[] key, String caption, String replyToMessageId)
            throws Exception {
        queueFileOffer(manifest, key, caption, replyToMessageId, false);
    }

    public synchronized void queueFileOffer(FileManifest manifest, byte[] key, String caption, String replyToMessageId,
            boolean forwarded) throws Exception {
        queueFileOffer(manifest, key, caption, replyToMessageId, forwarded,
                FileAttachmentMetadata.Presentation.DOCUMENT);
    }

    public synchronized void queueFileOffer(FileManifest manifest, byte[] key, String caption, String replyToMessageId,
            boolean forwarded, FileAttachmentMetadata.Presentation presentation) throws Exception {
        fileMessaging.queueFileOffer(manifest, key, caption, replyToMessageId, forwarded, presentation);
    }

    public void queueFileDecision(String peerId, String transferId, boolean accepted) throws Exception {
        fileMessaging.queueFileDecision(peerId, transferId, accepted);
    }

    public void queueFileLifecycle(String peerId, String transferId, FileControl.Type type, long revision)
            throws Exception {
        fileMessaging.queueFileLifecycle(peerId, transferId, type, revision);
    }

    public boolean queueFileCompletion(String transferId) throws Exception {
        return fileMessaging.queueFileCompletion(transferId);
    }

    public FileManifest readFileManifest(String transferId) throws Exception {
        return fileMessaging.readFileManifest(transferId);
    }

    public FileControl readFileOffer(String transferId) throws Exception {
        return fileMessaging.readFileOffer(transferId);
    }

    public String enqueueMessage(String destinationId, String text) throws Exception {
        return enqueueMessage(destinationId, text, null);
    }

    public synchronized String enqueueMessage(String destinationId, String text, String replyToMessageId)
            throws Exception {
        return enqueueMessage(destinationId, text, replyToMessageId, false);
    }

    public synchronized String enqueueMessage(String destinationId, String text, String replyToMessageId,
            boolean markEarlierRead) throws Exception {
        if (destinationId == null || !destinationId.matches("[0-9a-f]{64}")
                || identity.nodeId().equals(destinationId)) {
            throw new IllegalArgumentException("Invalid destination ID");
        }
        return enqueueContent(destinationId, new MessageContent(text, replyToMessageId), markEarlierRead);
    }

    private String enqueueContent(String destinationId, MessageContent content) throws Exception {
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
            notifyConversationsChanged();
            return messageId;
        } finally {
            Arrays.fill(plaintext, (byte) 0);
            if (localPayload != null)
                Arrays.fill(localPayload, (byte) 0);
        }
    }

    public synchronized ConversationMessage messageForCopy(String peer, String id) throws Exception {
        conversationHistory.validateConversationPeer(peer);
        var original = messageStorage.findMessageById(id)
                .orElseThrow(() -> new IllegalArgumentException("Message not found"));
        boolean belongs = identity.nodeId().equals(original.sourceId()) && peer.equals(original.destinationId())
                || identity.nodeId().equals(original.destinationId()) && peer.equals(original.sourceId());
        if (!belongs || !original.visible() || original.deleted())
            throw new IllegalArgumentException("Message not in conversation");
        return conversationHistory.toConversationMessage(original, peer);
    }

    public synchronized String forwardText(String peer, String id, String destination) throws Exception {
        var original = messageForCopy(peer, id);
        if (original.attachment() != null)
            throw new IllegalArgumentException("Use file-forward for attachments");
        return enqueueContent(destination, MessageContent.forwarded(original.text()));
    }

    public synchronized String retryText(String peer, String id) throws Exception {
        var original = messageForCopy(peer, id);
        if (!original.outgoing() || !"EXPIRED".equals(original.status()) || original.attachment() != null)
            throw new IllegalArgumentException("Only expired outgoing text can be retried");
        if (original.edited()) {
            return enqueueContent(peer, original.forwarded() ? MessageContent.forwarded(original.text())
                    : new MessageContent(original.text(), null));
        }
        if (!messageStorage.retryExpiredText(identity.nodeId(), peer, id))
            throw new IllegalStateException("Message changed or outbox quota exceeded");
        notifyConversationsChanged();
        return id;
    }

    public synchronized long editMessage(String destinationId, String messageId, String text)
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
            notifyConversationsChanged();
            return revision;
        } finally {
            Arrays.fill(plaintext, (byte) 0);
            if (localControl != null)
                Arrays.fill(localControl, (byte) 0);
            if (localEdit != null)
                Arrays.fill(localEdit, (byte) 0);
        }
    }

    public synchronized boolean deleteMessage(String peerId, String messageId, boolean forEveryone)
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
                            notifyConversationsChanged();
                            notifyFileOffersChanged();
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
                notifyConversationsChanged();
                notifyFileOffersChanged();
            }
            return changed;
        } finally {
            if (plaintext != null)
                Arrays.fill(plaintext, (byte) 0);
            if (local != null)
                Arrays.fill(local, (byte) 0);
        }
    }

    synchronized boolean importContent(Message received, MessageContent content, byte[] plaintext)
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
                    notifyFileOffersChanged();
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
                notifyFileOffersChanged();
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

    public synchronized void queuePendingReadReceipt() throws Exception {
        messagingPrivacy.queuePendingReadReceipt();
    }

    public Optional<Message> findNextPending(long now) throws SQLException {
        return messageStorage.findNextPending(identity.nodeId(), now);
    }

    public Optional<Message> findNextPending(long now, Set<String> excludedRecipients)
            throws SQLException {
        return messageStorage.findNextPending(identity.nodeId(), now, excludedRecipients);
    }

    public void wakePendingRecipients(Set<String> recipients, long now) throws SQLException {
        messageStorage.wakePendingRecipients(identity.nodeId(), recipients, now);
    }

    public boolean reserveAttempt(String messageId, long now, long retryAt)
            throws SQLException {
        return messageStorage.reserveAttempt(messageId, now, retryAt);
    }

    public void deferAttempt(String messageId, long retryAt) throws SQLException {
        messageStorage.deferAttempt(messageId, retryAt);
    }

    public void sendQueuedMessage(Message message) throws Exception {
        messageTransport.sendQueuedMessage(message);
    }

    public void handleDelivered(Packet packet) {
        messageTransport.handleDelivered(packet);
    }

    public void importOfflineMessage(OfflineEncryptionService.Envelope envelope,
            OfflineEncryptionService offlineEncryption) throws Exception {
        messageTransport.importOfflineMessage(envelope, offlineEncryption);
    }

    public HistoryExport.Result exportHistory(String peerId, Path destination,
            HistoryExport.Format format, boolean confirmPlaintext) throws Exception {
        return conversationHistory.exportHistory(peerId, destination, format, confirmPlaintext);
    }

    public HistorySearchPage searchHistory(
            String peerId, String query, int limit,
            HistorySearchPage.Cursor before) throws Exception {
        return conversationHistory.searchHistory(peerId, query, limit, before);
    }

    public List<ConversationMessage> getConversationHistory(String peerId, int limit)
            throws Exception {
        return conversationHistory.getConversationHistory(peerId, limit);
    }

    public List<ConversationMessage> getConversationHistory(String peerId, int limit, int offset)
            throws Exception {
        return conversationHistory.getConversationHistory(peerId, limit, offset);
    }

    public List<ConversationMessage> getConversationHistoryPrefix(String peerId, int limit) throws Exception {
        return conversationHistory.getConversationHistoryPrefix(peerId, limit);
    }

    public Optional<ConversationMessage> latestEditableMessage(String peerId) throws Exception {
        return conversationHistory.latestEditableMessage(peerId);
    }

    public HistoryWindow getHistoryWindow(String peerId, int limit, String anchor, String fallback, int newerCount)
            throws Exception {
        return conversationHistory.getHistoryWindow(peerId, limit, anchor, fallback, newerCount);
    }

    public OptionalInt historyOffset(String peerId, String messageId) throws SQLException {
        return conversationHistory.historyOffset(peerId, messageId);
    }

    public long archivedUnreadCount() throws SQLException {
        return conversationHistory.archivedUnreadCount();
    }

    public List<ConversationSummary> getConversations(int limit, int offset) throws Exception {
        return conversationHistory.getConversations(limit, offset);
    }

    public List<ConversationSummary> getConversations(int limit, int offset, boolean archived) throws Exception {
        return conversationHistory.getConversations(limit, offset, archived);
    }

    public List<ConversationSummary> getConversationsPrefix(int limit, boolean archived) throws Exception {
        return conversationHistory.getConversationsPrefix(limit, archived);
    }

    public List<ConversationSummary> getConversationsPrefix(int limit, boolean archived, Set<String> priority)
            throws Exception {
        return conversationHistory.getConversationsPrefix(limit, archived, priority);
    }

    public List<ConversationSummary> searchConversations(String query, int limit, int offset) throws Exception {
        return conversationHistory.searchConversations(query, limit, offset);
    }

    public synchronized void setConversationState(String peerId, MessageStorage.ConversationState state)
            throws SQLException {
        conversationHistory.validateConversationPeer(peerId);
        messageStorage.setConversationState(identity.nodeId(), peerId, state);
        notifyConversationsChanged();
    }

    public MessageStorage.ConversationState conversationState(String peerId) throws SQLException {
        conversationHistory.validateConversationPeer(peerId);
        return messageStorage.conversationState(peerId);
    }

    public synchronized int clearHistory(String peerId, boolean confirmed) throws Exception {
        conversationHistory.validateConversationPeer(peerId);
        if (!confirmed)
            throw new IllegalArgumentException("History clearance requires confirmation");
        int cancelled = 0;
        for (String id : messageStorage.activeConversationFiles(identity.nodeId(), peerId)) {
            if (Thread.currentThread().isInterrupted())
                throw new InterruptedException();
            if (deleteMessage(peerId, id, false))
                cancelled++;
        }
        var discard = new ArrayList<String>();
        for (var message : messageStorage.pendingControls(identity.nodeId(), peerId)) {
            if (Thread.currentThread().isInterrupted())
                throw new InterruptedException();
            if (!isCleanupControl(message))
                discard.add(message.messageId());
        }
        int cleared = messageStorage.clearConversation(identity.nodeId(), peerId, discard);
        notifyConversationsChanged();
        notifyFileOffersChanged();
        return Math.addExact(cleared, cancelled);
    }

    private boolean isCleanupControl(Message message) throws Exception {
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

    public synchronized int markRead(String peerId, List<String> messageIds) throws SQLException {
        return messagingPrivacy.markRead(peerId, messageIds);
    }

    public synchronized int markConversationRead(String peerId) throws SQLException {
        return messagingPrivacy.markConversationRead(peerId);
    }

    public Optional<FileAttachment> findFileAttachment(String transferId) throws Exception {
        return conversationHistory.findFileAttachment(transferId);
    }

    public void acceptOfflineReceipt(OfflineReceipt receipt, String authenticatedRelayId)
            throws Exception {
        messageTransport.acceptOfflineReceipt(receipt, authenticatedRelayId);
    }

    @FunctionalInterface
    public interface E2ESessionAccess {
        Optional<SessionKeys> findSession(String remoteNodeId);
    }
}
