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
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;

import tools.jackson.databind.ObjectMapper;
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
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.Objects;

public class MessagingService {

    private final NodeIdentity identity;
    private final MessageStorage messageStorage;
    private final ConversationHistory conversationHistory;
    private final FileMessaging fileMessaging;
    private final MessagingPrivacy messagingPrivacy;
    private final MessageTransport messageTransport;
    private final MessageOperations messageOperations;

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
        this.conversationHistory = new ConversationHistory(identity, messageStorage, historyEncryptionService);
        this.fileMessaging = new FileMessaging(identity, messageStorage, historyEncryptionService, conversationHistory,
                this::notifyConversationsChanged, this::notifyFileOffersChanged);
        this.messagingPrivacy = new MessagingPrivacy(identity, messageStorage, historyEncryptionService,
                this::notifyConversationsChanged);
        this.messageOperations = new MessageOperations(identity, messageStorage, historyEncryptionService,
                conversationHistory, fileMessaging, messagingPrivacy, this::notifyConversationsChanged,
                this::notifyFileOffersChanged);
        this.messageTransport = new MessageTransport(identity, sessionAccess::findSession, dataRoutingService,
                peerStorage,
                messageStorage, encryptionService, historyEncryptionService, signatureService, objectMapper,
                fileMessaging, this::allowPendingSend, this::importContent, this::notifyConversationsChanged);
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
        messageOperations.setIncomingFileHandler(handler);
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
        return messageOperations.enqueueMessage(destinationId, text, replyToMessageId, markEarlierRead);
    }

    public synchronized ConversationMessage messageForCopy(String peer, String id) throws Exception {
        return messageOperations.messageForCopy(peer, id);
    }

    public synchronized String forwardText(String peer, String id, String destination) throws Exception {
        var original = messageForCopy(peer, id);
        if (original.attachment() != null)
            throw new IllegalArgumentException("Use file-forward for attachments");
        return messageOperations.enqueueContent(destination, MessageContent.forwarded(original.text()));
    }

    public synchronized String retryText(String peer, String id) throws Exception {
        var original = messageForCopy(peer, id);
        if (!original.outgoing() || !"EXPIRED".equals(original.status()) || original.attachment() != null)
            throw new IllegalArgumentException("Only expired outgoing text can be retried");
        if (original.edited()) {
            return messageOperations.enqueueContent(peer,
                    original.forwarded() ? MessageContent.forwarded(original.text())
                            : new MessageContent(original.text(), null));
        }
        if (!messageStorage.retryExpiredText(identity.nodeId(), peer, id))
            throw new IllegalStateException("Message changed or outbox quota exceeded");
        notifyConversationsChanged();
        return id;
    }

    public synchronized long editMessage(String destinationId, String messageId, String text)
            throws Exception {
        return messageOperations.editMessage(destinationId, messageId, text);
    }

    public synchronized boolean deleteMessage(String peerId, String messageId, boolean forEveryone)
            throws Exception {
        return messageOperations.deleteMessage(peerId, messageId, forEveryone);
    }

    private synchronized boolean importContent(Message received, MessageContent content, byte[] plaintext)
            throws Exception {
        return messageOperations.importContent(received, content, plaintext);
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

    public boolean hasHistoryMessage(String peerId, String messageId) throws SQLException {
        return conversationHistory.hasHistoryMessage(peerId, messageId);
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
            if (!messageOperations.isCleanupControl(message))
                discard.add(message.messageId());
        }
        int cleared = messageStorage.clearConversation(identity.nodeId(), peerId, discard);
        notifyConversationsChanged();
        notifyFileOffersChanged();
        return Math.addExact(cleared, cancelled);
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
        /** Returns a caller-owned snapshot that must be closed. */
        Optional<SessionKeys> findSession(String remoteNodeId);

        default boolean hasSession(String remoteNodeId) {
            var keys = findSession(remoteNodeId);
            if (keys.isEmpty())
                return false;
            keys.get().close();
            return true;
        }
    }
}
