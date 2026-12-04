package io.github.q7nm.sencentra.identity;

import java.security.KeyPair;

public record NodeIdentity(String nodeId, KeyPair keyPair) {
}
