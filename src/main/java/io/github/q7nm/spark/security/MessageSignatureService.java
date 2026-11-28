package io.github.q7nm.spark.security;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;

public class MessageSignatureService {

    private static final byte[] DOMAIN = "SPARK-MESSAGE-SIGNATURE-V1".getBytes(StandardCharsets.UTF_8);

    public byte[] sign(
            PrivateKey privateKey,
            String messageId,
            String sourceId,
            String destinationId,
            byte[] encryptedPayload) throws Exception {

        if (privateKey == null) {
            throw new IllegalArgumentException("Private key must not be null");
        }

        byte[] data = createSignatureData(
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

        if (publicKey == null || signatureBytes == null || signatureBytes.length != 64) {
            return false;
        }

        byte[] data = createSignatureData(
                messageId,
                sourceId,
                destinationId,
                encryptedPayload);

        Signature signature = Signature.getInstance("Ed25519");
        signature.initVerify(publicKey);
        signature.update(data);

        return signature.verify(signatureBytes);
    }

    private byte[] createSignatureData(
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

        writeField(output, DOMAIN);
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
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);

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
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);

        return verify(
                publicKey,
                messageId,
                sourceId,
                destinationId,
                ackData,
                signatureBytes);
    }

    private void writeField(DataOutputStream output, byte[] value)
            throws IOException {

        output.writeInt(value.length);
        output.write(value);
    }
}