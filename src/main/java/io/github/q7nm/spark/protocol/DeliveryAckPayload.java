package io.github.q7nm.spark.protocol;

public record DeliveryAckPayload(
        String messageId,
        byte[] signature) {

    public DeliveryAckPayload {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("Message ID must not be empty");
        }

        if (signature == null || signature.length == 0) {
            throw new IllegalArgumentException("Signature must not be empty");
        }

        signature = signature.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }
}
