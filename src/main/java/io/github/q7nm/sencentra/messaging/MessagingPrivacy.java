package io.github.q7nm.sencentra.messaging;

import io.github.q7nm.sencentra.app.privacy.PrivacyService;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

final class MessagingPrivacy {

    private final NodeIdentity identity;
    private final MessageStorage messageStorage;
    private final HistoryEncryptionService historyEncryptionService;
    private final Runnable conversationsChanged;

    private volatile PrivacyService privacy;

    MessagingPrivacy(NodeIdentity identity, MessageStorage messageStorage,
            HistoryEncryptionService historyEncryptionService, Runnable conversationsChanged) {
        this.identity = identity;
        this.messageStorage = messageStorage;
        this.historyEncryptionService = historyEncryptionService;
        this.conversationsChanged = conversationsChanged;
    }

    void setPrivacy(PrivacyService value) {
        privacy = Objects.requireNonNull(value);
    }

    void configurePrivacy(PrivacyService.Preferences next)
            throws Exception {
        if (!next.readReceipts() || !privacy.preferences().readReceipts())
            discardReads(null);
        privacy.configure(next);
    }

    void blockPeer(String peer, boolean blocked) throws Exception {
        if (blocked || privacy.isBlocked(peer))
            discardReads(peer);
        privacy.setBlocked(peer, blocked);
    }

    boolean readAllowed(String peer) {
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

    boolean allowPendingSend(Message message) throws Exception {
        if (!readAllowed(message.destinationId()) && isReadControl(message)) {
            messageStorage.discardPendingReads(identity.nodeId(), message.destinationId(),
                    List.of(message.messageId()));
            return false;
        }
        var current = messageStorage.findMessageById(message.messageId());
        return current.isPresent()
                && ("QUEUED".equals(current.get().status()) || "SENT".equals(current.get().status()));
    }

    void requireIncoming(String peer) {
        if (privacy != null && !privacy.incomingAllowed(peer))
            throw new SecurityException("Incoming message not permitted");
    }

    void queuePendingReadReceipt() throws Exception {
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

    int markRead(String peerId, List<String> messageIds) throws SQLException {
        int changed = messageStorage.markRead(identity.nodeId(), peerId, messageIds, readAllowed(peerId));
        if (changed > 0)
            conversationsChanged.run();
        return changed;
    }

    int markConversationRead(String peerId) throws SQLException {
        int changed = messageStorage.markConversationRead(identity.nodeId(), peerId, readAllowed(peerId));
        if (changed > 0)
            conversationsChanged.run();
        return changed;
    }
}
