package io.github.q7nm.sencentra.protocol.payload.handshake;

import io.github.q7nm.sencentra.identity.NodeIdentity;

public record HelloPayload(
        String nodeId,
        byte[] publicKey,
        byte[] nonce,
        byte[] ephemeralPublicKey) {

    public HelloPayload {
        if (nodeId == null || !NodeIdentity.isCanonicalId(nodeId)) {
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
