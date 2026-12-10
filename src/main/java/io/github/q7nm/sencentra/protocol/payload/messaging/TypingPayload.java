package io.github.q7nm.sencentra.protocol.payload.messaging;

public record TypingPayload(byte[] ciphertext) {

    public TypingPayload {
        if (ciphertext == null || ciphertext.length != 38) {
            throw new IllegalArgumentException("Invalid typing ciphertext");
        }
        ciphertext = ciphertext.clone();
    }

    @Override
    public byte[] ciphertext() {
        return ciphertext.clone();
    }
}
