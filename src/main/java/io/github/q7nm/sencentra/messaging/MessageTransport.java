package io.github.q7nm.sencentra.messaging;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

import tools.jackson.databind.ObjectMapper;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.messaging.model.ReceivedMessage;
import io.github.q7nm.sencentra.peer.PeerInfo;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.protocol.payload.messaging.DataPayload;
import io.github.q7nm.sencentra.protocol.payload.messaging.DeliveryAckPayload;
import io.github.q7nm.sencentra.protocol.payload.messaging.SessionMissingPayload;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.offline.OfflineReceipt;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.session.SessionKeys;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

final class MessageTransport {

    private final NodeIdentity identity;
    private final Function<String, Optional<SessionKeys>> sessionAccess;
    private final DataRoutingService dataRoutingService;
    private final PeerStorage peerStorage;
    private final MessageStorage messageStorage;
    private final EncryptionService encryptionService;
    private final HistoryEncryptionService historyEncryptionService;
    private final MessageSignatureService signatureService;
    private final ObjectMapper objectMapper;
    private final FileMessaging fileMessaging;
    private final PendingSendCheck pendingSendCheck;
    private final ContentImporter contentImporter;
    private final Runnable conversationsChanged;
    private final SessionRecovery recovery = new SessionRecovery();

    private volatile Consumer<ReceivedMessage> messageHandler = message -> {
    };
    private volatile Consumer<String> deliveryHandler = messageId -> {
    };

    MessageTransport(NodeIdentity identity, Function<String, Optional<SessionKeys>> sessionAccess,
            DataRoutingService dataRoutingService, PeerStorage peerStorage, MessageStorage messageStorage,
            EncryptionService encryptionService,
            HistoryEncryptionService historyEncryptionService, MessageSignatureService signatureService,
            ObjectMapper objectMapper, FileMessaging fileMessaging, PendingSendCheck pendingSendCheck,
            ContentImporter contentImporter, Runnable conversationsChanged) {
        this.identity = identity;
        this.sessionAccess = sessionAccess;
        this.dataRoutingService = dataRoutingService;
        this.peerStorage = peerStorage;
        this.messageStorage = messageStorage;
        this.encryptionService = encryptionService;
        this.historyEncryptionService = historyEncryptionService;
        this.signatureService = signatureService;
        this.objectMapper = objectMapper;
        this.fileMessaging = fileMessaging;
        this.pendingSendCheck = pendingSendCheck;
        this.contentImporter = contentImporter;
        this.conversationsChanged = conversationsChanged;
    }

    void setMessageHandler(Consumer<ReceivedMessage> handler) {
        if (handler == null) {
            throw new IllegalArgumentException("Message handler must not be null");
        }

        this.messageHandler = handler;
    }

    void setDeliveryHandler(Consumer<String> handler) {
        if (handler == null) {
            throw new IllegalArgumentException("Delivery handler must not be null");
        }

        this.deliveryHandler = handler;
    }

    void sendQueuedMessage(Message message) throws Exception {
        if (!pendingSendCheck.allow(message))
            return;
        if (!identity.nodeId().equals(message.sourceId())
                || !("QUEUED".equals(message.status()) || "SENT".equals(message.status()))) {
            throw new IllegalArgumentException("Message is not pending");
        }

        SessionKeys keys = sessionAccess.apply(message.destinationId())
                .orElseThrow(() -> new IllegalStateException("No secure session"));
        byte[] localPayload = message.localPayload();
        byte[] plaintext = null;
        byte[] encryptedPayload;

        try (keys) {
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

        long retryAt = System.currentTimeMillis() + 30_000;
        if (pendingSendCheck.allow(message) && messageStorage.recordTransmission(message.messageId(), encryptedPayload,
                retryAt)) {
            recovery.remember(message.messageId(), message.destinationId(), SessionRecovery.hash(encryptedPayload),
                    retryAt);
            dataRoutingService.sendRoutedPacket(packet);
            if (messageStorage.markSent(message.messageId())) {
                conversationsChanged.run();
            }
        }
    }

    void handleDelivered(Packet packet) {
        try {
            if (packet == null) {
                throw new IllegalArgumentException("Packet must not be null");
            }

            switch (packet.type()) {
                case DATA -> receiveMessage(packet);
                case DELIVERY_ACK -> receiveDeliveryAck(packet);
                case SESSION_MISSING -> receiveSessionMissing(packet);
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

        var session = sessionAccess.apply(packet.sourceId());
        if (session.isEmpty()) {
            encryptionService.validateEnvelope(payload.encryptedPayload());
            sendSessionMissing(packet, payload);
            return;
        }
        SessionKeys keys = session.orElseThrow();

        byte[] plaintext;
        try (keys) {
            plaintext = encryptionService.decrypt(
                    keys,
                    payload.messageId(),
                    packet.sourceId(),
                    identity.nodeId(),
                    payload.encryptedPayload());
        }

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
                newMessage = contentImporter.importContent(received, content, plaintext);
            } finally {
                Arrays.fill(localPayload, (byte) 0);
            }

            if (newMessage) {
                conversationsChanged.run();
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

    void importOfflineMessage(OfflineEncryptionService.Envelope envelope,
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
            inserted = contentImporter.importContent(received, content, plaintext);
        } finally {
            Arrays.fill(localPayload, (byte) 0);
        }

        if (!inserted) {
            verifyOfflineDuplicate(messageStorage.findMessageById(envelope.messageId())
                    .orElseThrow(), envelope, plaintext);
            return;
        }

        conversationsChanged.run();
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

    void acceptOfflineReceipt(OfflineReceipt receipt, String authenticatedRelayId)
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
            fileMessaging.wakeAfterResumeReceipt(stored.get());
            conversationsChanged.run();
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

        recovery.forget(payload.messageId());
        if (messageStorage.markDelivered(payload.messageId())) {
            fileMessaging.wakeAfterResumeReceipt(storedMessage);
            conversationsChanged.run();
            if (!storedMessage.control())
                try {
                    deliveryHandler.accept(payload.messageId());
                } catch (RuntimeException exception) {
                    System.err.println("[sencentra] Delivery listener failed: " + exception.getMessage());
                }
        }
    }

    private void sendSessionMissing(Packet request, DataPayload data) throws Exception {
        if (!recovery.allowNotice(request.sourceId()))
            return;
        byte[] hash = SessionRecovery.hash(data.encryptedPayload());
        byte[] signature = signatureService.signSessionMissing(identity.keyPair().getPrivate(), data.messageId(),
                identity.nodeId(), request.sourceId(), hash);
        var payload = new SessionMissingPayload(data.messageId(), hash, signature);
        Packet notice = new Packet(PacketType.SESSION_MISSING, identity.nodeId(), request.sourceId(),
                data.messageId(), 0, List.of(), 0, objectMapper.valueToTree(payload));
        List<String> reversePath = new ArrayList<>(request.path());
        Collections.reverse(reversePath);
        dataRoutingService.sendAlongPath(notice, reversePath);
    }

    private void receiveSessionMissing(Packet packet) throws Exception {
        validateDestination(packet);
        SessionMissingPayload.requireShape(packet.payload());
        var payload = JsonDecoding.tree(objectMapper, packet.payload(), SessionMissingPayload.class);
        if (!packet.requestId().equals(payload.messageId()))
            throw new GeneralSecurityException("Session missing ID mismatch");
        var expected = recovery.find(payload.messageId(), packet.sourceId(), payload.ciphertextHash(),
                System.currentTimeMillis());
        if (expected.isEmpty())
            return;
        PublicKey peerKey = findPeerPublicKey(packet.sourceId());
        if (!signatureService.verifySessionMissing(peerKey, payload.messageId(), packet.sourceId(), identity.nodeId(),
                payload.ciphertextHash(), payload.signature()))
            throw new GeneralSecurityException("Invalid session missing signature");
        var stored = messageStorage.findMessageById(payload.messageId());
        if (stored.isEmpty())
            return;
        Message message = stored.orElseThrow();
        byte[] ciphertext = message.encryptedPayload();
        if (!identity.nodeId().equals(message.sourceId()) || !packet.sourceId().equals(message.destinationId())
                || !MessageDigest.isEqual(SessionRecovery.hash(ciphertext), payload.ciphertextHash())
                || !pendingSendCheck.allow(message))
            return;
        long now = System.currentTimeMillis();
        var attempt = expected.orElseThrow();
        if (recovery.claim(payload.messageId(), attempt, now))
            messageStorage.expediteTransmission(payload.messageId(), identity.nodeId(), packet.sourceId(), ciphertext,
                    attempt.retryAt(), now);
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
    interface PendingSendCheck {

        boolean allow(Message message) throws Exception;
    }

    @FunctionalInterface
    interface ContentImporter {

        boolean importContent(Message received, MessageContent content, byte[] plaintext) throws Exception;
    }
}
