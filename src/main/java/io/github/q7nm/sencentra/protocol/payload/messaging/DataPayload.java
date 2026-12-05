package io.github.q7nm.sencentra.protocol.payload.messaging;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;

public record DataPayload(String messageId, byte[] encryptedPayload, byte[] signature) {

    public DataPayload {
        if (messageId == null || !CanonicalUuid.matchesParsed(messageId)) {
            throw new IllegalArgumentException("Invalid message UUID");
        }

        if (encryptedPayload == null || encryptedPayload.length == 0
                || encryptedPayload.length > 512 * 1024) {
            throw new IllegalArgumentException("Invalid encrypted payload");
        }

        if (signature == null || signature.length != 64) {
            throw new IllegalArgumentException("Invalid Ed25519 signature");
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