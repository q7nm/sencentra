package io.github.q7nm.spark.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.model.Message;
import io.github.q7nm.spark.protocol.DataPayload;
import io.github.q7nm.spark.protocol.DeliveryAckPayload;
import io.github.q7nm.spark.protocol.Packet;
import io.github.q7nm.spark.protocol.PacketType;
import io.github.q7nm.spark.security.EncryptionService;
import io.github.q7nm.spark.security.MessageSignatureService;
import io.github.q7nm.spark.security.SessionKeys;
import io.github.q7nm.spark.storage.MessageStorage;

import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.List;
import java.util.UUID;

public class MessagingService {

    private final EncryptionService encryptionService;
    private final MessageSignatureService signatureService;
    private final ObjectMapper objectMapper;
    private final MessageStorage messageStorage;

    public MessagingService(
            EncryptionService encryptionService,
            MessageSignatureService signatureService,
            ObjectMapper objectMapper,
            MessageStorage messageStorage) {
        this.encryptionService = encryptionService;
        this.signatureService = signatureService;
        this.objectMapper = objectMapper;
        this.messageStorage = messageStorage;
    }

    public Packet createMessage(
            NodeIdentity identity,
            String destinationId,
            SessionKeys sessionKeys,
            String messageText) throws Exception {

        if (identity == null || destinationId == null || destinationId.isBlank()
                || sessionKeys == null || messageText == null || messageText.isBlank()) {
            throw new IllegalArgumentException("Invalid message arguments");
        }

        String messageId = UUID.randomUUID().toString();
        String sourceId = identity.nodeId();

        byte[] plaintext = messageText.getBytes(StandardCharsets.UTF_8);

        byte[] encryptedPayload = encryptionService.encrypt(
                sessionKeys,
                messageId,
                sourceId,
                destinationId,
                plaintext);

        byte[] signature = signatureService.sign(
                identity.keyPair().getPrivate(),
                messageId,
                sourceId,
                destinationId,
                encryptedPayload);

        DataPayload dataPayload = new DataPayload(
                messageId,
                encryptedPayload,
                signature);

        Packet packet = new Packet(
                PacketType.DATA,
                sourceId,
                destinationId,
                null,
                0,
                List.of(),
                0,
                objectMapper.valueToTree(dataPayload));

        Message message = new Message(
                messageId,
                sourceId,
                destinationId,
                encryptedPayload,
                System.currentTimeMillis(),
                "PENDING");

        boolean saved = messageStorage.saveMessageIfAbsent(message);

        if (!saved) {
            throw new IllegalStateException("Message could not be saved");
        }

        return packet;
    }

    public String receiveMessage(
            Packet packet,
            NodeIdentity localIdentity,
            SessionKeys sessionKeys,
            PublicKey senderPublicKey) throws Exception {

        if (packet == null || packet.type() != PacketType.DATA) {
            throw new IllegalArgumentException("Invalid packet");
        }

        if (localIdentity == null || sessionKeys == null || senderPublicKey == null) {
            throw new IllegalArgumentException("Missing security parameters");
        }

        if (!localIdentity.nodeId().equals(packet.destinationId())) {
            throw new IllegalArgumentException("Message is not addressed to this node");
        }

        DataPayload dataPayload = objectMapper.treeToValue(
                packet.payload(),
                DataPayload.class);

        boolean signatureValid = signatureService.verify(
                senderPublicKey,
                dataPayload.messageId(),
                packet.sourceId(),
                packet.destinationId(),
                dataPayload.encryptedPayload(),
                dataPayload.signature());

        if (!signatureValid) {
            throw new SecurityException("Invalid message signature");
        }

        if (messageStorage.findMessageById(dataPayload.messageId()).isPresent()) {
            throw new SecurityException("Duplicate message");
        }

        byte[] plaintext = encryptionService.decrypt(
                sessionKeys,
                dataPayload.messageId(),
                packet.sourceId(),
                packet.destinationId(),
                dataPayload.encryptedPayload());

        Message message = new Message(
                dataPayload.messageId(),
                packet.sourceId(),
                packet.destinationId(),
                dataPayload.encryptedPayload(),
                System.currentTimeMillis(),
                "RECEIVED");

        boolean saved = messageStorage.saveMessageIfAbsent(message);

        if (!saved) {
            throw new SecurityException("Duplicate message");
        }

        return new String(plaintext, StandardCharsets.UTF_8);
    }

    public Packet createDeliveryAck(
            NodeIdentity receiverIdentity,
            String messageId,
            String originalSenderId) throws Exception {

        if (receiverIdentity == null || messageId == null || messageId.isBlank()
                || originalSenderId == null || originalSenderId.isBlank()) {
            throw new IllegalArgumentException("Invalid delivery acknowledgment arguments");
        }

        String sourceId = receiverIdentity.nodeId();

        byte[] signature = signatureService.signDeliveryAck(
                receiverIdentity.keyPair().getPrivate(),
                messageId,
                sourceId,
                originalSenderId);

        DeliveryAckPayload payload = new DeliveryAckPayload(
                messageId,
                signature);

        return new Packet(
                PacketType.DELIVERY_ACK,
                sourceId,
                originalSenderId,
                null,
                0,
                List.of(),
                0,
                objectMapper.valueToTree(payload));
    }

    public void receiveDeliveryAck(
            Packet packet,
            NodeIdentity localIdentity,
            PublicKey receiverPublicKey) throws Exception {

        if (packet == null || packet.type() != PacketType.DELIVERY_ACK) {
            throw new IllegalArgumentException("Invalid delivery acknowledgment packet");
        }

        if (localIdentity == null || receiverPublicKey == null) {
            throw new IllegalArgumentException("Missing security parameters");
        }

        if (!localIdentity.nodeId().equals(packet.destinationId())) {
            throw new IllegalArgumentException("Acknowledgment is not addressed to this node");
        }

        DeliveryAckPayload payload = objectMapper.treeToValue(
                packet.payload(),
                DeliveryAckPayload.class);

        boolean valid = signatureService.verifyDeliveryAck(
                receiverPublicKey,
                payload.messageId(),
                packet.sourceId(),
                packet.destinationId(),
                payload.signature());

        if (!valid) {
            throw new SecurityException("Invalid delivery acknowledgment signature");
        }

        Message message = messageStorage.findMessageById(payload.messageId())
                .orElseThrow(() -> new SecurityException("Unknown message"));

        if (!message.sourceId().equals(localIdentity.nodeId())
                || !message.destinationId().equals(packet.sourceId())) {
            throw new SecurityException("Delivery acknowledgment does not match message");
        }

        messageStorage.updateStatus(payload.messageId(), "DELIVERED");
    }
}