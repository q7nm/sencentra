package io.github.q7nm.sencentra.identity;

import java.security.KeyPair;
import java.util.regex.Pattern;

public record NodeIdentity(String nodeId, KeyPair keyPair) {
    private static final Pattern NODE_ID = Pattern.compile("[0-9a-f]{64}");

    /** Checks the canonical encoding, not the authenticity of the identity. */
    public static boolean isCanonicalId(String nodeId) {
        return NODE_ID.matcher(nodeId).matches();
    }
}
