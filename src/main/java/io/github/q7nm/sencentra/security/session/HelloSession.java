package io.github.q7nm.sencentra.security.session;

import java.security.KeyPair;

import io.github.q7nm.sencentra.protocol.payload.handshake.HelloPayload;

public record HelloSession(HelloPayload payload, KeyPair ephemeralKeyPair) {

    public HelloSession {
        if (payload == null || ephemeralKeyPair == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }
    }
}
