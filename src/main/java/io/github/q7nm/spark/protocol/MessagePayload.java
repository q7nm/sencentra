package io.github.q7nm.spark.protocol;

public record MessagePayload(
        String messageId,
        long createdAt,
        byte[] encryptedPayload,
        byte[] signature) {

    public MessagePayload {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("Message ID must not be empty");
        }

        if (createdAt <= 0) {
            throw new IllegalArgumentException("Invalid message timestamp");
        }

        if (encryptedPayload == null || encryptedPayload.length == 0) {
            throw new IllegalArgumentException("Encrypted payload must not be empty");
        }

        if (signature == null || signature.length == 0) {
            throw new IllegalArgumentException("Signature must not be empty");
        }

        encryptedPayload = encryptedPayload.clone();
        signature = signature.clone();
    }

    @Override
    public byte[] encryptedPayload() {
        return encryptedPayload.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }
}
