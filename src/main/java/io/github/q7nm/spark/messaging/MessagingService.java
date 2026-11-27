package io.github.q7nm.spark.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.model.Message;
import io.github.q7nm.spark.model.PeerInfo;
import io.github.q7nm.spark.model.ReceivedMessage;
import io.github.q7nm.spark.protocol.DeliveryAckPayload;
import io.github.q7nm.spark.protocol.MessagePayload;
import io.github.q7nm.spark.protocol.Packet;
import io.github.q7nm.spark.protocol.PacketType;
import io.github.q7nm.spark.routing.DataRoutingService;
import io.github.q7nm.spark.security.EncryptionService;
import io.github.q7nm.spark.security.MessageSignatureService;
import io.github.q7nm.spark.security.SessionKeys;
import io.github.q7nm.spark.storage.MessageStorage;
import io.github.q7nm.spark.storage.PeerStorage;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

public class MessagingService {

    private final NodeIdentity identity;
    private final E2ESessionAccess sessionAccess;
    private final DataRoutingService dataRoutingService;
    private final PeerStorage peerStorage;
    private final MessageStorage messageStorage;
    private final EncryptionService encryptionService;
    private final MessageSignatureService signatureService;
    private final ObjectMapper objectMapper;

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
            MessageSignatureService signatureService,
            ObjectMapper objectMapper) {

        if (identity == null || identity.keyPair() == null
                || sessionAccess == null || dataRoutingService == null
                || peerStorage == null || messageStorage == null
                || encryptionService == null || signatureService == null
                || objectMapper == null) {
            throw new IllegalArgumentException("Dependencies must not be null");
        }

        this.identity = identity;
        this.sessionAccess = sessionAccess;
        this.dataRoutingService = dataRoutingService;
        this.peerStorage = peerStorage;
        this.messageStorage = messageStorage;
        this.encryptionService = encryptionService;
        this.signatureService = signatureService;
        this.objectMapper = objectMapper;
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

    public String sendMessage(String destinationId, String text) throws Exception {
        if (destinationId == null || destinationId.isBlank()) {
            throw new IllegalArgumentException("Destination ID must not be empty");
        }

        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Message must not be empty");
        }

        if (identity.nodeId().equals(destinationId)) {
            throw new IllegalArgumentException("Cannot send a message to self");
        }

        SessionKeys keys = sessionAccess.findSession(destinationId)
                .orElseThrow(() -> new IllegalStateException(
                        "No secure session. Run 'session <nodeId>' first"));

        String messageId = UUID.randomUUID().toString();
        long createdAt = System.currentTimeMillis();

        byte[] encryptedPayload = encryptionService.encrypt(
                keys,
                messageId,
                identity.nodeId(),
                destinationId,
                text.getBytes(StandardCharsets.UTF_8));

        byte[] signature = signatureService.sign(
                identity.keyPair().getPrivate(),
                messageId,
                identity.nodeId(),
                destinationId,
                encryptedPayload);

        MessagePayload payload = new MessagePayload(
                messageId,
                createdAt,
                encryptedPayload,
                signature);

        messageStorage.saveMessage(new Message(
                messageId,
                identity.nodeId(),
                destinationId,
                encryptedPayload,
                createdAt,
                "SENT"));

        Packet packet = new Packet(
                PacketType.DATA,
                identity.nodeId(),
                destinationId,
                messageId,
                0,
                List.of(),
                0,
                objectMapper.valueToTree(payload));

        try {
            dataRoutingService.sendRoutedPacket(packet);
        } catch (Exception exception) {
            messageStorage.updateStatus(messageId, "FAILED");
            throw exception;
        }

        return messageId;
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

        MessagePayload payload = objectMapper.treeToValue(
                packet.payload(),
                MessagePayload.class);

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

        SessionKeys keys = sessionAccess.findSession(packet.sourceId())
                .orElseThrow(() -> new GeneralSecurityException(
                        "No secure session for message sender"));

        byte[] plaintext = encryptionService.decrypt(
                keys,
                payload.messageId(),
                packet.sourceId(),
                identity.nodeId(),
                payload.encryptedPayload());

        String text = new String(plaintext, StandardCharsets.UTF_8);

        boolean newMessage = messageStorage.saveMessageIfAbsent(new Message(
                payload.messageId(),
                packet.sourceId(),
                identity.nodeId(),
                payload.encryptedPayload(),
                payload.createdAt(),
                "RECEIVED"));

        if (newMessage) {
            messageHandler.accept(new ReceivedMessage(
                    payload.messageId(),
                    packet.sourceId(),
                    text,
                    System.currentTimeMillis()));
        }

        sendDeliveryAck(packet, payload.messageId());
    }

    private void receiveDeliveryAck(Packet packet) throws Exception {
        validateDestination(packet);

        DeliveryAckPayload payload = objectMapper.treeToValue(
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

        messageStorage.updateStatus(payload.messageId(), "DELIVERED");
        deliveryHandler.accept(payload.messageId());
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
