package io.github.q7nm.spark.security;

import java.security.PublicKey;

import io.github.q7nm.spark.protocol.HelloPayload;

public record VerifiedHello(HelloPayload payload, PublicKey identityPublicKey, PublicKey ephemeralPublicKey) {

    public VerifiedHello {
        if (payload == null || identityPublicKey == null
                || ephemeralPublicKey == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }
    }
}
