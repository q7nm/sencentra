package io.github.q7nm.sencentra.security;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;

public class MessageSignatureService {

    private static final byte[] DOMAIN = "SENCENTRA-MESSAGE-SIGNATURE-V1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SESSION_MISSING_DOMAIN = "SENCENTRA-SESSION-MISSING-V1"
            .getBytes(StandardCharsets.UTF_8);

    public byte[] sign(
            PrivateKey privateKey,
            String messageId,
            String sourceId,
            String destinationId,
            byte[] encryptedPayload) throws Exception {

        return sign(DOMAIN, privateKey, messageId, sourceId, destinationId, encryptedPayload);
    }

    private byte[] sign(byte[] domain, PrivateKey privateKey, String messageId, String sourceId,
            String destinationId, byte[] encryptedPayload) throws Exception {
        if (privateKey == null) {
            throw new IllegalArgumentException("Private key must not be null");
        }

        byte[] data = createSignatureData(domain,
                messageId,
                sourceId,
                destinationId,
                encryptedPayload);

        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(privateKey);
        signature.update(data);

        return signature.sign();
    }

    public boolean verify(
            PublicKey publicKey,
            String messageId,
            String sourceId,
            String destinationId,
            byte[] encryptedPayload,
            byte[] signatureBytes) throws Exception {

        return verify(DOMAIN, publicKey, messageId, sourceId, destinationId, encryptedPayload, signatureBytes);
    }

    private boolean verify(byte[] domain, PublicKey publicKey, String messageId, String sourceId,
            String destinationId, byte[] encryptedPayload, byte[] signatureBytes) throws Exception {
        if (publicKey == null || signatureBytes == null || signatureBytes.length != 64) {
            return false;
        }

        byte[] data = createSignatureData(domain,
                messageId,
                sourceId,
                destinationId,
                encryptedPayload);

        Signature signature = Signature.getInstance("Ed25519");
        signature.initVerify(publicKey);
        signature.update(data);

        return signature.verify(signatureBytes);
    }

    private byte[] createSignatureData(byte[] domain,
            String messageId,
            String sourceId,
            String destinationId,
            byte[] encryptedPayload) throws IOException {

        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("Message ID must not be empty");
        }

        if (sourceId == null || sourceId.isBlank()) {
            throw new IllegalArgumentException("Source ID must not be empty");
        }

        if (destinationId == null || destinationId.isBlank()) {
            throw new IllegalArgumentException("Destination ID must not be empty");
        }

        if (encryptedPayload == null || encryptedPayload.length == 0) {
            throw new IllegalArgumentException("Encrypted payload must not be empty");
        }

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(buffer);

        writeField(output, domain);
        writeField(output, messageId.getBytes(StandardCharsets.UTF_8));
        writeField(output, sourceId.getBytes(StandardCharsets.UTF_8));
        writeField(output, destinationId.getBytes(StandardCharsets.UTF_8));
        writeField(output, encryptedPayload);

        output.flush();

        return buffer.toByteArray();
    }

    public byte[] signDeliveryAck(
            PrivateKey privateKey,
            String messageId,
            String sourceId,
            String destinationId) throws Exception {

        byte[] ackData = ("DELIVERY_ACK:" + messageId)
                .getBytes(StandardCharsets.UTF_8);

        return sign(
                privateKey,
                messageId,
                sourceId,
                destinationId,
                ackData);
    }

    public boolean verifyDeliveryAck(
            PublicKey publicKey,
            String messageId,
            String sourceId,
            String destinationId,
            byte[] signatureBytes) throws Exception {

        byte[] ackData = ("DELIVERY_ACK:" + messageId)
                .getBytes(StandardCharsets.UTF_8);

        return verify(
                publicKey,
                messageId,
                sourceId,
                destinationId,
                ackData,
                signatureBytes);
    }

    public byte[] signSessionMissing(PrivateKey key, String messageId, String recipientId, String senderId,
            byte[] ciphertextHash) throws Exception {
        if (ciphertextHash == null || ciphertextHash.length != 32)
            throw new IllegalArgumentException("Invalid ciphertext hash");
        return sign(SESSION_MISSING_DOMAIN, key, messageId, recipientId, senderId, ciphertextHash);
    }

    public boolean verifySessionMissing(PublicKey key, String messageId, String recipientId, String senderId,
            byte[] ciphertextHash, byte[] signature) throws Exception {
        return ciphertextHash != null && ciphertextHash.length == 32
                && verify(SESSION_MISSING_DOMAIN, key, messageId, recipientId, senderId, ciphertextHash, signature);
    }

    private void writeField(DataOutputStream output, byte[] value)
            throws IOException {

        output.writeInt(value.length);
        output.write(value);
    }
}