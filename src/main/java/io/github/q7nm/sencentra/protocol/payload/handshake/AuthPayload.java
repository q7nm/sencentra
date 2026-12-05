package io.github.q7nm.sencentra.protocol.payload.handshake;

import io.github.q7nm.sencentra.identity.NodeIdentity;

public record AuthPayload(String signerNodeId, byte[] signature) {

    public AuthPayload {
        if (signerNodeId == null
                || !NodeIdentity.isCanonicalId(signerNodeId)) {
            throw new IllegalArgumentException("Invalid signer node ID");
        }

        if (signature == null || signature.length == 0
                || signature.length > 128) {
            throw new IllegalArgumentException("Invalid signature");
        }

        signature = signature.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }
}
