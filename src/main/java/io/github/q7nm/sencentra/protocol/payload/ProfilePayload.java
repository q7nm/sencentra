package io.github.q7nm.sencentra.protocol.payload;

public record ProfilePayload(byte[] ciphertext, byte[] signature) {
    public static final int MAX_CIPHERTEXT = 136 * 1024;

    public ProfilePayload {
        if (ciphertext == null || ciphertext.length < 30 || ciphertext.length > MAX_CIPHERTEXT
                || signature == null || signature.length != 64)
            throw new IllegalArgumentException("Invalid profile payload");
        ciphertext = ciphertext.clone();
        signature = signature.clone();
    }

    @Override
    public byte[] ciphertext() {
        return ciphertext.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }
}
