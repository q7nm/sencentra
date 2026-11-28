package io.github.q7nm.spark.protocol.payload.handshake;

public record E2EReadyPayload(byte[] keyConfirmation) {

    public E2EReadyPayload {
        if (keyConfirmation == null || keyConfirmation.length != 32) {
            throw new IllegalArgumentException("Invalid key confirmation");
        }

        keyConfirmation = keyConfirmation.clone();
    }

    @Override
    public byte[] keyConfirmation() {
        return keyConfirmation.clone();
    }
}
