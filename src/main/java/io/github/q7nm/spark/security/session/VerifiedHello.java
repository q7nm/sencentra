package io.github.q7nm.spark.security.session;

import java.security.PublicKey;

import io.github.q7nm.spark.protocol.payload.handshake.HelloPayload;

public record VerifiedHello(HelloPayload payload, PublicKey identityPublicKey, PublicKey ephemeralPublicKey) {

    public VerifiedHello {
        if (payload == null || identityPublicKey == null
                || ephemeralPublicKey == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }
    }
}
