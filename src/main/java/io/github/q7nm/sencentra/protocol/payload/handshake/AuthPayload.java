package io.github.q7nm.sencentra.protocol.payload.handshake;

import java.util.regex.Pattern;

public record AuthPayload(String signerNodeId, byte[] signature) {

    private static final Pattern NODE_ID_PATTERN = Pattern.compile("[0-9a-f]{64}");

    public AuthPayload {
        if (signerNodeId == null
                || !NODE_ID_PATTERN.matcher(signerNodeId).matches()) {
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
