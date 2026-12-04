package io.github.q7nm.sencentra.protocol.payload.messaging;

public record DeliveryAckPayload(String messageId, byte[] signature) {

    public DeliveryAckPayload {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("Message ID must not be empty");
        }

        if (signature == null || signature.length != 64) {
            throw new IllegalArgumentException("Invalid signature");
        }

        signature = signature.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }
}
