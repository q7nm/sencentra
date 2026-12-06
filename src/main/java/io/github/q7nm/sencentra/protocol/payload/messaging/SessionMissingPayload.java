package io.github.q7nm.sencentra.protocol.payload.messaging;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/** A refusal bound to exactly one signed DATA ciphertext. */
public record SessionMissingPayload(String messageId, byte[] ciphertextHash, byte[] signature) {
    public static final int MAX_FRAME_BYTES = 4096;

    public SessionMissingPayload {
        if (!CanonicalUuid.isValid(messageId) || ciphertextHash == null || ciphertextHash.length != 32
                || signature == null || signature.length != 64)
            throw new IllegalArgumentException("Invalid session missing payload");
        ciphertextHash = ciphertextHash.clone();
        signature = signature.clone();
    }

    @Override
    public byte[] ciphertextHash() {
        return ciphertextHash.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }

    public static void requireShape(@Nullable JsonNode node) {
        if (node == null || !node.isObject() || node.size() != 3 || !node.path("messageId").isString()
                || !CanonicalUuid.isValid(node.path("messageId").stringValue())
                || !boundedBytes(node.path("ciphertextHash"), 32) || !boundedBytes(node.path("signature"), 64))
            throw new IllegalArgumentException("Invalid session missing payload shape");
    }

    private static boolean boundedBytes(JsonNode node, int size) {
        if (node.isBinary()) {
            byte[] value = node.binaryValue();
            return value != null && value.length == size;
        }
        if (!node.isString() || node.stringValue().length() != 4 * ((size + 2) / 3))
            return false;
        byte[] value = node.binaryValue();
        return value != null && value.length == size;
    }
}
