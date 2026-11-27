package io.github.q7nm.spark.identity;

import java.security.KeyPair;

public record NodeIdentity(String nodeId, KeyPair keyPair) {
}
