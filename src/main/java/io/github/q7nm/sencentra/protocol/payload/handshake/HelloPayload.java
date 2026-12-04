package io.github.q7nm.sencentra.protocol.payload.handshake;

import java.util.regex.Pattern;

public record HelloPayload(
        String nodeId,
        byte[] publicKey,
        byte[] nonce,
        byte[] ephemeralPublicKey) {

    private static final Pattern NODE_ID_PATTERN = Pattern.compile("[0-9a-f]{64}");

    public HelloPayload {
        if (nodeId == null || !NODE_ID_PATTERN.matcher(nodeId).matches()) {
            throw new IllegalArgumentException("Invalid node ID");
        }

        if (publicKey == null || publicKey.length == 0
                || publicKey.length > 256) {
            throw new IllegalArgumentException("Invalid public key");
        }

        if (nonce == null || nonce.length != 32) {
            throw new IllegalArgumentException("Invalid nonce");
        }

        if (ephemeralPublicKey == null || ephemeralPublicKey.length == 0
                || ephemeralPublicKey.length > 256) {
            throw new IllegalArgumentException("Invalid ephemeral public key");
        }

        publicKey = publicKey.clone();
        nonce = nonce.clone();
        ephemeralPublicKey = ephemeralPublicKey.clone();
    }

    @Override
    public byte[] publicKey() {
        return publicKey.clone();
    }

    @Override
    public byte[] nonce() {
        return nonce.clone();
    }

    @Override
    public byte[] ephemeralPublicKey() {
        return ephemeralPublicKey.clone();
    }
}
