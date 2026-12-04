package io.github.q7nm.sencentra.messaging;

import io.github.q7nm.sencentra.protocol.JsonDecoding;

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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.peer.PeerInfo;
import io.github.q7nm.sencentra.protocol.payload.messaging.DataPayload;
import io.github.q7nm.sencentra.protocol.payload.messaging.DeliveryAckPayload;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.offline.OfflineReceipt;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.security.session.SessionKeys;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Optional;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.Objects;

public class MessagingService {

    private final NodeIdentity identity;
    private final E2ESessionAccess sessionAccess;
    private final DataRoutingService dataRoutingService;
    private final PeerStorage peerStorage;
    private final MessageStorage messageStorage;
    private final EncryptionService encryptionService;
    private final HistoryEncryptionService historyEncryptionService;
    private final MessageSignatureService signatureService;
    private final ObjectMapper objectMapper;

    private final List<Runnable> conversationListeners = new CopyOnWriteArrayList<>();

    private volatile io.github.q7nm.sencentra.app.privacy.PrivacyService privacy;

    public void setPrivacy(io.github.q7nm.sencentra.app.privacy.PrivacyService value) {
        privacy = Objects.requireNonNull(value);
    }

    public synchronized void configurePrivacy(io.github.q7nm.sencentra.app.privacy.PrivacyService.Preferences next)
            throws Exception {
        if (!next.readReceipts() || !privacy.preferences().readReceipts())
            discardReads(null);
        privacy.configure(next);
    }

    public synchronized void blockPeer(String peer, boolean blocked) throws Exception {
        if (blocked || privacy.isBlocked(peer))
            discardReads(peer);
        privacy.setBlocked(peer, blocked);
    }

    private boolean readAllowed(String peer) {
        return privacy == null || privacy.readAllowed(peer);
    }

    private boolean isReadControl(Message message) throws Exception {
        if (!message.control() || message.fileOffer() || message.localPayload() == null)
            return false;
        byte[] sealed = message.localPayload(), plain = null;
        try {
            plain = historyEncryptionService.decrypt(sealed, message.messageId(), message.sourceId(),
                    message.destinationId());
            return !FileControl.matches(plain) && MessageContent.decode(plain).isReadReceipt();
        } finally {
            Arrays.fill(sealed, (byte) 0);
            if (plain != null)
                Arrays.fill(plain, (byte) 0);
        }
    }

    private void discardReads(String peer) throws Exception {
        var ids = new ArrayList<String>();
        for (var message : messageStorage.pendingControls(identity.nodeId(), peer))
            if (isReadControl(message))
                ids.add(message.messageId());
        messageStorage.discardPendingReads(identity.nodeId(), peer, ids);
    }

    public synchronized boolean allowPendingSend(Message message) throws Exception {
        if (!readAllowed(message.destinationId()) && isReadControl(message)) {
            messageStorage.discardPendingReads(identity.nodeId(), message.destinationId(),
                    List.of(message.messageId()));
            return false;
        }
        var current = messageStorage.findMessageById(message.messageId());
        return current.isPresent()
                && ("QUEUED".equals(current.get().status()) || "SENT".equals(current.get().status()));
    }

    private void requireIncoming(String peer) {
        if (privacy != null && !privacy.incomingAllowed(peer))
            throw new SecurityException("Incoming message not permitted");
    }

    private volatile Runnable fileOffersChanged = () -> {
    };
    private volatile Consumer<io.github.q7nm.sencentra.messaging.model.ReceivedFileOffer> incomingFileHandler = file -> {
    };
    private volatile Consumer<ReceivedMessage> messageHandler = message -> {
    };
    private volatile Consumer<String> deliveryHandler = messageId -> {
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
        this.sessionAccess = sessionAccess;
        this.dataRoutingService = dataRoutingService;
        this.peerStorage = peerStorage;
        this.messageStorage = messageStorage;
        this.encryptionService = encryptionService;
        this.historyEncryptionService = historyEncryptionService;
        this.signatureService = signatureService;
        this.objectMapper = objectMapper;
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
        if (handler == null) {
            throw new IllegalArgumentException("Message handler must not be null");
        }

        this.messageHandler = handler;
    }

    public void setDeliveryHandler(Consumer<String> handler) {
        if (handler == null) {
            throw new IllegalArgumentException("Delivery handler must not be null");
        }

        this.deliveryHandler = handler;
    }

    public void setIncomingFileHandler(Consumer<io.github.q7nm.sencentra.messaging.model.ReceivedFileOffer> handler) {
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
        if (!identity.nodeId().equals(manifest.sourceId()))
            throw new SecurityException("Wrong file author");
        validateReplyTarget(manifest.destinationId(), replyToMessageId);
        try (var control = FileControl
                .offer(new FileAttachmentMetadata(manifest, caption, replyToMessageId, forwarded, presentation), key)) {
            queueFileControl(manifest.destinationId(), manifest.transferId(), control);
        }
    }

    public void queueFileDecision(String peerId, String transferId, boolean accepted) throws Exception {
        try (var control = FileControl.decision(transferId, accepted)) {
            queueFileControl(peerId, UUID.randomUUID().toString(), control);
        }
    }

    public void queueFileLifecycle(String peerId, String transferId, FileControl.Type type, long revision)
            throws Exception {
        try (var control = FileControl.lifecycle(type, transferId, revision)) {
            queueFileControl(peerId, UUID.randomUUID().toString(), control);
        }
    }

    public boolean queueFileCompletion(String transferId) throws Exception {
        var row = messageStorage.findFileOffer(transferId).orElseThrow();
        if (!identity.nodeId().equals(row.destinationId()))
            throw new SecurityException("Only recipient may complete file");
        try (var offer = readFileOffer(transferId)) {
            byte[] key = offer.copyKey();
            byte[] proof = null;
            try {
                proof = io.github.q7nm.sencentra.files.crypto.FileProof.create(offer.manifest(), key, true, -1);
                String id = UUID
                        .nameUUIDFromBytes(("SENCENTRA-FILE-COMPLETE-V1:" + transferId + ":" + identity.nodeId())
                                .getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                        .toString();
                try (var control = FileControl.completion(transferId, proof)) {
                    return queueFileControl(row.sourceId(), id, control);
                }
            } finally {
                Arrays.fill(key, (byte) 0);
                if (proof != null)
                    Arrays.fill(proof, (byte) 0);
            }
        }
    }

    private boolean queueFileControl(String peerId, String id, FileControl control) throws Exception {
        control.validateFor(id, identity.nodeId(), peerId);
        byte[] plain = control.encode();
        byte[] sealed = null;
        try {
            sealed = historyEncryptionService.encrypt(plain, id, identity.nodeId(), peerId);
            Message queued = new Message(id, identity.nodeId(), peerId, new byte[0], sealed,
                    System.currentTimeMillis(), "QUEUED", false, true);
            if (control.type() == FileControl.Type.COMPLETE) {
                boolean inserted = recordFileCompletion(queued, control);
                if (inserted)
                    notifyFileOffersChanged();
                return inserted;
            }
            if (control.type() == FileControl.Type.OFFER) {
                recordAttachmentOffer(queued, control);
                notifyConversationsChanged();
            } else if (FileControl.isLifecycle(control.type())) {
                messageStorage.recordFileLifecycle(queued, control.transferId(), control.type(), control.revision());
            } else {
                messageStorage.recordFileDecision(queued, control.transferId(),
                        control.type() == FileControl.Type.ACCEPT);
            }
            notifyFileOffersChanged();
            return true;
        } finally {
            Arrays.fill(plain, (byte) 0);
            if (sealed != null)
                Arrays.fill(sealed, (byte) 0);
        }
    }

    private boolean recordAttachmentOffer(Message message, FileControl offer) throws Exception {
        byte[] metadata = offer.attachment().encode();
        byte[] sealed = null;
        try {
            sealed = historyEncryptionService.encrypt(metadata, message.messageId(), message.sourceId(),
                    message.destinationId());
            return messageStorage.recordFileOffer(message, offer.manifest().createdAt(), sealed);
        } finally {
            Arrays.fill(metadata, (byte) 0);
            if (sealed != null)
                Arrays.fill(sealed, (byte) 0);
        }
    }

    private boolean recordFileCompletion(Message message, FileControl completion) throws Exception {
        var row = messageStorage.findFileOffer(completion.transferId());
        if (row.isEmpty() || ("RECEIVED".equals(message.status())
                && (row.get().delivered()
                        || row.get().state() != io.github.q7nm.sencentra.files.model.FileOffer.State.ACCEPTED)))
            return messageStorage.recordFileCompletion(message, completion.transferId(), -1);
        try (var offer = readFileOffer(completion.transferId())) {
            var manifest = offer.manifest();
            if (!manifest.destinationId().equals(message.sourceId())
                    || !manifest.sourceId().equals(message.destinationId()))
                throw new SecurityException("Invalid file completion participants");
            byte[] key = offer.copyKey();
            byte[] proof = completion.copyProof();
            try {
                if (!io.github.q7nm.sencentra.files.crypto.FileProof.verify(manifest, key, true, -1, proof))
                    throw new SecurityException("Invalid final file proof");
                return messageStorage.recordFileCompletion(message, completion.transferId(), manifest.chunkCount());
            } finally {
                Arrays.fill(key, (byte) 0);
                Arrays.fill(proof, (byte) 0);
            }
        }
    }

    public FileManifest readFileManifest(String transferId) throws Exception {
        var message = messageStorage.findMessageById(transferId).orElseThrow();
        if (!message.fileOffer()) {
            try (var offer = readFileOffer(transferId)) {
                return offer.manifest();
            }
        }
        if (!(identity.nodeId().equals(message.sourceId()) || identity.nodeId().equals(message.destinationId())))
            throw new SecurityException("Foreign attachment");
        var row = messageStorage.findAttachment(transferId).orElseThrow();
        byte[] sealed = row.metadata();
        byte[] plain = null;
        try {
            plain = historyEncryptionService.decrypt(sealed, transferId, message.sourceId(), message.destinationId());
            var manifest = FileAttachmentMetadata.decode(plain).manifest();
            if (!transferId.equals(manifest.transferId()) || !message.sourceId().equals(manifest.sourceId())
                    || !message.destinationId().equals(manifest.destinationId()))
                throw new GeneralSecurityException("Invalid attachment manifest context");
            return manifest;
        } finally {
            Arrays.fill(sealed, (byte) 0);
            if (plain != null)
                Arrays.fill(plain, (byte) 0);
        }
    }

    public FileControl readFileOffer(String transferId) throws Exception {
        var row = messageStorage.findFileOffer(transferId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown file offer"));
        var message = messageStorage.findMessageById(transferId).orElseThrow();
        if (!message.control() || !row.sourceId().equals(message.sourceId())
                || !row.destinationId().equals(message.destinationId())
                || !(identity.nodeId().equals(row.sourceId()) || identity.nodeId().equals(row.destinationId()))) {
            throw new SecurityException("Invalid file offer ownership");
        }
        byte[] local = message.localPayload();
        if (local == null)
            throw new IllegalStateException("File key no longer retained");
        byte[] plain = null;
        FileControl control = null;
        try {
            plain = historyEncryptionService.decrypt(local, transferId, row.sourceId(), row.destinationId());
            control = FileControl.decode(plain);
            if (control.type() != FileControl.Type.OFFER)
                throw new SecurityException("Not a file offer");
            control.validateFor(transferId, row.sourceId(), row.destinationId());
            FileControl result = control;
            control = null;
            return result;
        } finally {
            if (control != null)
                control.close();
            if (plain != null)
                Arrays.fill(plain, (byte) 0);
            if (local != null)
                Arrays.fill(local, (byte) 0);
        }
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
        validateConversationPeer(destinationId);
        validateReplyTarget(destinationId, content.replyToMessageId());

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
                messageStorage.saveOutgoingAndMarkRead(message, readAllowed(destinationId));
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
        validateConversationPeer(peer);
        var original = messageStorage.findMessageById(id)
                .orElseThrow(() -> new IllegalArgumentException("Message not found"));
        boolean belongs = identity.nodeId().equals(original.sourceId()) && peer.equals(original.destinationId())
                || identity.nodeId().equals(original.destinationId()) && peer.equals(original.sourceId());
        if (!belongs || !original.visible() || original.deleted())
            throw new IllegalArgumentException("Message not in conversation");
        return toConversationMessage(original, peer);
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

    private void validateReplyTarget(String destinationId, String replyToMessageId) throws SQLException {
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
                    && (row.state() == io.github.q7nm.sencentra.files.model.FileOffer.State.PENDING
                            || row.state() == io.github.q7nm.sencentra.files.model.FileOffer.State.ACCEPTED));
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

    private synchronized boolean importContent(Message received, MessageContent content, byte[] plaintext)
            throws Exception {
        if (content != null && (!content.isControl() || content.isEdit()))
            requireIncoming(received.sourceId());
        if (content == null) {
            try (var file = FileControl.decode(plaintext)) {
                file.validateFor(received.messageId(), received.sourceId(), received.destinationId());
                if (file.type() == FileControl.Type.OFFER)
                    requireIncoming(received.sourceId());
                boolean inserted = file.type() == FileControl.Type.OFFER
                        ? recordAttachmentOffer(received, file)
                        : file.type() == FileControl.Type.COMPLETE
                                ? recordFileCompletion(received, file)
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
                                        .accept(new io.github.q7nm.sencentra.messaging.model.ReceivedFileOffer(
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
                .filter(nonnullValue -> java.util.Objects.requireNonNull(nonnullValue).fileOffer()).isPresent())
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
        var pending = messageStorage.findPendingRead(identity.nodeId());
        if (pending.isEmpty())
            return;
        var target = pending.get();
        if (!readAllowed(target.peerId())) {
            messageStorage.discardPendingReads(identity.nodeId(), target.peerId(), List.of());
            return;
        }
        byte[] plaintext = MessageContent.readReceipt(target.messageId()).encode();
        String id = UUID.randomUUID().toString();
        byte[] local = null;
        try {
            local = historyEncryptionService.encrypt(plaintext, id, identity.nodeId(), target.peerId());
            messageStorage.queueReadReceipt(target.messageId(), new Message(id, identity.nodeId(),
                    target.peerId(), new byte[0], local, System.currentTimeMillis(), "QUEUED", false, true));
        } finally {
            Arrays.fill(plaintext, (byte) 0);
            if (local != null)
                Arrays.fill(local, (byte) 0);
        }
    }

    public java.util.Optional<Message> findNextPending(long now) throws SQLException {
        return messageStorage.findNextPending(identity.nodeId(), now);
    }

    public java.util.Optional<Message> findNextPending(long now, java.util.Set<String> excludedRecipients)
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
        if (!allowPendingSend(message))
            return;
        if (!identity.nodeId().equals(message.sourceId())
                || !("QUEUED".equals(message.status()) || "SENT".equals(message.status()))) {
            throw new IllegalArgumentException("Message is not pending");
        }

        SessionKeys keys = sessionAccess.findSession(message.destinationId())
                .orElseThrow(() -> new IllegalStateException("No secure session"));
        byte[] localPayload = message.localPayload();
        byte[] plaintext = null;
        byte[] encryptedPayload;

        try {
            plaintext = historyEncryptionService.decrypt(localPayload,
                    message.messageId(), message.sourceId(), message.destinationId());
            if (!message.control())
                MessageContent.normalizeStoredForward(plaintext);
            encryptedPayload = encryptionService.encrypt(keys,
                    message.messageId(), message.sourceId(), message.destinationId(), plaintext);
        } finally {
            if (plaintext != null)
                Arrays.fill(plaintext, (byte) 0);
            if (localPayload != null)
                Arrays.fill(localPayload, (byte) 0);
        }

        byte[] signature = signatureService.sign(
                identity.keyPair().getPrivate(), message.messageId(),
                message.sourceId(), message.destinationId(), encryptedPayload);

        DataPayload payload = new DataPayload(message.messageId(), encryptedPayload, signature);
        Packet packet = new Packet(PacketType.DATA, message.sourceId(),
                message.destinationId(), message.messageId(), 0, List.of(), 0,
                objectMapper.valueToTree(payload));

        if (allowPendingSend(message) && messageStorage.recordTransmission(message.messageId(), encryptedPayload,
                System.currentTimeMillis() + 30_000)) {
            dataRoutingService.sendRoutedPacket(packet);
            if (messageStorage.markSent(message.messageId())) {
                notifyConversationsChanged();
            }
        }
    }

    public void handleDelivered(Packet packet) {
        try {
            if (packet == null) {
                throw new IllegalArgumentException("Packet must not be null");
            }

            switch (packet.type()) {
                case DATA -> receiveMessage(packet);
                case DELIVERY_ACK -> receiveDeliveryAck(packet);
                default -> throw new IllegalArgumentException(
                        "Unsupported messaging packet: " + packet.type());
            }
        } catch (Exception exception) {
            throw new IllegalStateException("Message processing failed", exception);
        }
    }

    private void receiveMessage(Packet packet) throws Exception {
        validateDestination(packet);

        DataPayload payload = JsonDecoding.tree(objectMapper,
                packet.payload(),
                DataPayload.class);

        if (!packet.requestId().equals(payload.messageId())) {
            throw new GeneralSecurityException("Message ID mismatch");
        }

        PublicKey senderPublicKey = findPeerPublicKey(packet.sourceId());

        boolean validSignature = signatureService.verify(
                senderPublicKey,
                payload.messageId(),
                packet.sourceId(),
                identity.nodeId(),
                payload.encryptedPayload(),
                payload.signature());

        if (!validSignature) {
            throw new GeneralSecurityException("Invalid message signature");
        }

        var existing = messageStorage.findMessageById(payload.messageId());
        if (existing.isPresent()) {
            verifyDuplicate(existing.get(), packet);
            sendDeliveryAck(packet, payload.messageId());
            return;
        }

        SessionKeys keys = sessionAccess.findSession(packet.sourceId())
                .orElseThrow(() -> new GeneralSecurityException(
                        "No secure session for message sender"));

        byte[] plaintext = encryptionService.decrypt(
                keys,
                payload.messageId(),
                packet.sourceId(),
                identity.nodeId(),
                payload.encryptedPayload());

        long receivedAt = System.currentTimeMillis();

        try {
            var content = FileControl.matches(plaintext) ? null
                    : MessageContent.decode(plaintext).validateFor(payload.messageId());
            boolean control = content == null || content.isControl();
            byte[] localPayload = historyEncryptionService.encrypt(
                    plaintext,
                    payload.messageId(),
                    packet.sourceId(),
                    identity.nodeId());

            boolean newMessage;

            try {
                var received = new Message(payload.messageId(), packet.sourceId(),
                        identity.nodeId(), payload.encryptedPayload(), localPayload,
                        receivedAt, "RECEIVED", !control, control);
                newMessage = importContent(received, content, plaintext);
            } finally {
                Arrays.fill(localPayload, (byte) 0);
            }

            if (newMessage) {
                notifyConversationsChanged();
                if (content != null && !control)
                    try {
                        messageHandler.accept(new ReceivedMessage(
                                payload.messageId(), packet.sourceId(), content.text(), receivedAt,
                                content.replyToMessageId()));
                    } catch (RuntimeException exception) {
                        System.err.println("[sencentra] Message listener failed: " + exception.getMessage());
                    }
            } else {
                verifyDuplicate(messageStorage.findMessageById(payload.messageId())
                        .orElseThrow(), packet);
            }
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }

        sendDeliveryAck(packet, payload.messageId());
    }

    public void importOfflineMessage(OfflineEncryptionService.Envelope envelope,
            OfflineEncryptionService offlineEncryption) throws Exception {
        Objects.requireNonNull(envelope);
        byte[] plaintext = offlineEncryption.decrypt(envelope);
        try {
            saveOfflineMessage(envelope, plaintext);
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    private void saveOfflineMessage(OfflineEncryptionService.Envelope envelope,
            byte[] plaintext) throws Exception {
        if (!identity.nodeId().equals(envelope.destinationId())
                || identity.nodeId().equals(envelope.sourceId())
                || plaintext == null || plaintext.length == 0
                || plaintext.length > OfflineEncryptionService.MAX_PLAINTEXT_BYTES) {
            throw new GeneralSecurityException("Invalid offline message");
        }

        var content = FileControl.matches(plaintext) ? null
                : MessageContent.decode(plaintext).validateFor(envelope.messageId());
        boolean control = content == null || content.isControl();

        var existing = messageStorage.findMessageById(envelope.messageId());
        if (existing.isPresent()) {
            verifyOfflineDuplicate(existing.get(), envelope, plaintext);
            return;
        }

        var peer = peerStorage.findPeerById(envelope.sourceId());
        if (peer.isPresent() && !Arrays.equals(peer.get().publicKey(), envelope.senderIdentityKey())) {
            throw new GeneralSecurityException("Offline sender identity mismatch");
        }
        if (peer.isEmpty() && peerStorage.countPeers() < NetworkLimits.MAX_GOSSIP_PEERS) {
            peerStorage.rememberAuthenticatedPeer(envelope.sourceId(), envelope.senderIdentityKey());
        }

        long receivedAt = System.currentTimeMillis();
        byte[] localPayload = historyEncryptionService.encrypt(plaintext, envelope.messageId(),
                envelope.sourceId(), identity.nodeId());
        boolean inserted;
        try {
            var received = new Message(envelope.messageId(), envelope.sourceId(), identity.nodeId(),
                    envelope.ciphertext(), localPayload, receivedAt, "RECEIVED",
                    !control, control);
            inserted = importContent(received, content, plaintext);
        } finally {
            Arrays.fill(localPayload, (byte) 0);
        }

        if (!inserted) {
            verifyOfflineDuplicate(messageStorage.findMessageById(envelope.messageId())
                    .orElseThrow(), envelope, plaintext);
            return;
        }

        notifyConversationsChanged();
        if (content == null || control)
            return;
        try {
            messageHandler.accept(new ReceivedMessage(envelope.messageId(), envelope.sourceId(),
                    content.text(), receivedAt, content.replyToMessageId()));
        } catch (RuntimeException exception) {
            System.err.println("[sencentra] Message listener failed: " + exception.getMessage());
        }
    }

    private void verifyOfflineDuplicate(Message stored, OfflineEncryptionService.Envelope envelope,
            byte[] plaintext) throws Exception {
        if (!("RECEIVED".equals(stored.status()) || stored.deleted()) || !envelope.sourceId().equals(stored.sourceId())
                || !identity.nodeId().equals(stored.destinationId())) {
            throw new GeneralSecurityException("Offline message ID collision");
        }
        if (stored.deleted() || (stored.fileOffer() && stored.localPayload() == null))
            return;
        byte[] localPayload = stored.localPayload();
        byte[] original = null;
        try {
            original = historyEncryptionService.decrypt(localPayload, stored.messageId(),
                    stored.sourceId(), stored.destinationId());
            if (!MessageDigest.isEqual(original, plaintext)) {
                throw new GeneralSecurityException("Conflicting offline message content");
            }
        } finally {
            if (original != null)
                Arrays.fill(original, (byte) 0);
            if (localPayload != null)
                Arrays.fill(localPayload, (byte) 0);
        }
    }

    private void verifyDuplicate(Message stored, Packet packet) throws GeneralSecurityException {
        if (!("RECEIVED".equals(stored.status()) || stored.deleted())
                || !packet.sourceId().equals(stored.sourceId())
                || !identity.nodeId().equals(stored.destinationId())) {
            throw new GeneralSecurityException("Message ID collision");
        }
    }

    public HistoryExport.Result exportHistory(String peerId, java.nio.file.Path destination,
            HistoryExport.Format format, boolean confirmPlaintext) throws Exception {
        return new HistoryExport(identity.nodeId(), messageStorage, historyEncryptionService)
                .export(peerId, destination, format, confirmPlaintext);
    }

    public io.github.q7nm.sencentra.messaging.model.HistorySearchPage searchHistory(
            String peerId, String query, int limit,
            io.github.q7nm.sencentra.messaging.model.HistorySearchPage.Cursor before) throws Exception {
        return new HistorySearch(identity.nodeId(), messageStorage, historyEncryptionService)
                .search(peerId, query, limit, before);
    }

    public List<ConversationMessage> getConversationHistory(String peerId, int limit)
            throws Exception {
        return getConversationHistory(peerId, limit, 0);
    }

    public List<ConversationMessage> getConversationHistory(String peerId, int limit, int offset)
            throws Exception {
        return toHistory(peerId, messageStorage.findHistoryRows(identity.nodeId(), peerId, limit, offset));
    }

    public List<ConversationMessage> getConversationHistoryPrefix(String peerId, int limit) throws Exception {
        return toHistory(peerId, messageStorage.findHistoryRowsPrefix(identity.nodeId(), peerId, limit));
    }

    public Optional<ConversationMessage> latestEditableMessage(String peerId) throws Exception {
        validateConversationPeer(peerId);
        var row = messageStorage.findLatestEditableMessage(identity.nodeId(), peerId);
        return row.isPresent() ? Optional.of(toConversationMessage(row.get(), peerId)) : Optional.empty();
    }

    public HistoryWindow getHistoryWindow(String peerId, int limit, String anchor, String fallback, int newerCount)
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

    public java.util.OptionalInt historyOffset(String peerId, String messageId) throws SQLException {
        validateConversationPeer(peerId);
        return messageStorage.historyOffset(identity.nodeId(), peerId, messageId);
    }

    public long archivedUnreadCount() throws SQLException {
        return messageStorage.archivedUnreadCount(identity.nodeId());
    }

    public List<ConversationSummary> getConversations(int limit, int offset) throws Exception {
        return getConversations(limit, offset, false);
    }

    public List<ConversationSummary> getConversations(int limit, int offset, boolean archived) throws Exception {
        return conversationSummaries(messageStorage.findConversations(identity.nodeId(), limit, offset, archived));
    }

    public List<ConversationSummary> getConversationsPrefix(int limit, boolean archived) throws Exception {
        return conversationSummaries(messageStorage.findConversationsPrefix(identity.nodeId(), limit, archived));
    }

    public List<ConversationSummary> getConversationsPrefix(int limit, boolean archived, Set<String> priority)
            throws Exception {
        return conversationSummaries(
                messageStorage.findConversationsPrefix(identity.nodeId(), limit, archived, priority));
    }

    public List<ConversationSummary> searchConversations(String query, int limit, int offset) throws Exception {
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

    public synchronized void setConversationState(String peerId, MessageStorage.ConversationState state)
            throws SQLException {
        validateConversationPeer(peerId);
        messageStorage.setConversationState(identity.nodeId(), peerId, state);
        notifyConversationsChanged();
    }

    public MessageStorage.ConversationState conversationState(String peerId) throws SQLException {
        validateConversationPeer(peerId);
        return messageStorage.conversationState(peerId);
    }

    private void validateConversationPeer(String peerId) {
        if (peerId == null || !peerId.matches("[0-9a-f]{64}") || identity.nodeId().equals(peerId))
            throw new IllegalArgumentException("Invalid conversation peer");
    }

    public synchronized int clearHistory(String peerId, boolean confirmed) throws Exception {
        validateConversationPeer(peerId);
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
        int changed = messageStorage.markRead(identity.nodeId(), peerId, messageIds, readAllowed(peerId));
        if (changed > 0)
            notifyConversationsChanged();
        return changed;
    }

    public synchronized int markConversationRead(String peerId) throws SQLException {
        int changed = messageStorage.markConversationRead(identity.nodeId(), peerId, readAllowed(peerId));
        if (changed > 0)
            notifyConversationsChanged();
        return changed;
    }

    private ConversationMessage toConversationMessage(Message message, String peerId)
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

    public java.util.Optional<FileAttachment> findFileAttachment(String transferId) throws Exception {
        var found = messageStorage.findAttachment(transferId);
        if (found.isEmpty())
            return java.util.Optional.empty();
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
            return java.util.Optional.of(attachmentView(row, metadata));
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

    private void wakeAfterResumeReceipt(Message stored) throws Exception {
        if (!stored.control())
            return;
        byte[] sealed = stored.localPayload();
        if (sealed == null)
            return;
        byte[] plain = null;
        try {
            plain = historyEncryptionService.decrypt(sealed, stored.messageId(),
                    stored.sourceId(), stored.destinationId());
            if (!FileControl.matches(plain))
                return;
            try (var control = FileControl.decode(plain)) {
                if (control.type() == FileControl.Type.RESUME
                        && messageStorage.wakeResumedOutgoing(control.transferId(), stored.sourceId(),
                                stored.destinationId(), control.revision())) {
                    notifyFileOffersChanged();
                }
            }
        } finally {
            Arrays.fill(sealed, (byte) 0);
            if (plain != null)
                Arrays.fill(plain, (byte) 0);
        }
    }

    public void acceptOfflineReceipt(OfflineReceipt receipt, String authenticatedRelayId)
            throws Exception {
        if (!identity.nodeId().equals(receipt.senderId())
                || !authenticatedRelayId.equals(receipt.relayId())) {
            throw new GeneralSecurityException("Offline receipt identity mismatch");
        }
        receipt.verify();
        var stored = messageStorage.findMessageById(receipt.messageId());
        if (stored.isEmpty())
            return;
        if (!identity.nodeId().equals(stored.get().sourceId())
                || !receipt.recipientId().equals(stored.get().destinationId())) {
            throw new GeneralSecurityException("Receipt does not match original message");
        }
        if (messageStorage.markOfflineDelivered(receipt.messageId(), identity.nodeId(),
                receipt.recipientId(), receipt.relayId(), receipt.reservationId())) {
            wakeAfterResumeReceipt(stored.get());
            notifyConversationsChanged();
            if (!stored.get().control())
                try {
                    deliveryHandler.accept(receipt.messageId());
                } catch (RuntimeException exception) {
                    System.err.println("[sencentra] Delivery listener failed: " + exception.getMessage());
                }
        }
    }

    private void receiveDeliveryAck(Packet packet) throws Exception {
        validateDestination(packet);

        DeliveryAckPayload payload = JsonDecoding.tree(objectMapper,
                packet.payload(),
                DeliveryAckPayload.class);

        if (!packet.requestId().equals(payload.messageId())) {
            throw new GeneralSecurityException("Delivery acknowledgement ID mismatch");
        }

        PublicKey peerPublicKey = findPeerPublicKey(packet.sourceId());

        boolean validSignature = signatureService.verifyDeliveryAck(
                peerPublicKey,
                payload.messageId(),
                packet.sourceId(),
                identity.nodeId(),
                payload.signature());

        if (!validSignature) {
            throw new GeneralSecurityException(
                    "Invalid delivery acknowledgement signature");
        }

        Message storedMessage = messageStorage.findMessageById(payload.messageId())
                .orElseThrow(() -> new IllegalStateException(
                        "Acknowledged message was not found"));

        if (!identity.nodeId().equals(storedMessage.sourceId())
                || !packet.sourceId().equals(storedMessage.destinationId())) {
            throw new GeneralSecurityException(
                    "Delivery acknowledgement does not match the message");
        }

        if (messageStorage.markDelivered(payload.messageId())) {
            wakeAfterResumeReceipt(storedMessage);
            notifyConversationsChanged();
            if (!storedMessage.control())
                try {
                    deliveryHandler.accept(payload.messageId());
                } catch (RuntimeException exception) {
                    System.err.println("[sencentra] Delivery listener failed: " + exception.getMessage());
                }
        }
    }

    private void sendDeliveryAck(Packet request, String messageId) throws Exception {
        byte[] signature = signatureService.signDeliveryAck(
                identity.keyPair().getPrivate(),
                messageId,
                identity.nodeId(),
                request.sourceId());

        DeliveryAckPayload payload = new DeliveryAckPayload(
                messageId,
                signature);

        Packet acknowledgement = new Packet(
                PacketType.DELIVERY_ACK,
                identity.nodeId(),
                request.sourceId(),
                messageId,
                0,
                List.of(),
                0,
                objectMapper.valueToTree(payload));

        List<String> reversePath = new ArrayList<>(request.path());
        Collections.reverse(reversePath);

        dataRoutingService.sendAlongPath(acknowledgement, reversePath);
    }

    private PublicKey findPeerPublicKey(String peerId)
            throws SQLException, GeneralSecurityException {

        PeerInfo peer = peerStorage.findPeerById(peerId)
                .orElseThrow(() -> new GeneralSecurityException(
                        "Unknown message sender: " + peerId));

        byte[] publicKeyBytes = peer.publicKey();

        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(publicKeyBytes);

        String calculatedNodeId = HexFormat.of().formatHex(hash);

        if (!calculatedNodeId.equals(peerId)) {
            throw new GeneralSecurityException(
                    "Stored public key does not match peer ID");
        }

        return KeyFactory.getInstance("Ed25519").generatePublic(
                new X509EncodedKeySpec(publicKeyBytes));
    }

    private void validateDestination(Packet packet)
            throws GeneralSecurityException {

        if (!identity.nodeId().equals(packet.destinationId())) {
            throw new GeneralSecurityException(
                    "Packet is addressed to another node");
        }

        if (packet.sourceId() == null || packet.sourceId().isBlank()
                || packet.requestId() == null || packet.requestId().isBlank()
                || packet.payload() == null || packet.payload().isNull()) {
            throw new IllegalArgumentException("Invalid messaging packet");
        }

        if (packet.sourceId().equals(identity.nodeId())) {
            throw new GeneralSecurityException("Message source cannot be local node");
        }
    }

    @FunctionalInterface
    public interface E2ESessionAccess {
        java.util.Optional<SessionKeys> findSession(String remoteNodeId);
    }
}
