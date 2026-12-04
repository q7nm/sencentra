
package io.github.q7nm.sencentra.protocol.payload.handshake;

public record E2EAuthPayload(AuthPayload authentication, byte[] keyConfirmation) {

    public E2EAuthPayload {
        if (authentication == null) {
            throw new IllegalArgumentException("Authentication must not be null");
        }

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
