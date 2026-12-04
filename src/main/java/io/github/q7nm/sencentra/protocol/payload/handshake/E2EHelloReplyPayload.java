package io.github.q7nm.sencentra.protocol.payload.handshake;

public record E2EHelloReplyPayload(HelloPayload hello, AuthPayload authentication) {

    public E2EHelloReplyPayload {
        if (hello == null) {
            throw new IllegalArgumentException("Hello payload must not be null");
        }

        if (authentication == null) {
            throw new IllegalArgumentException("Authentication must not be null");
        }

        if (!hello.nodeId().equals(authentication.signerNodeId())) {
            throw new IllegalArgumentException("Signer ID does not match hello identity");
        }
    }
}
