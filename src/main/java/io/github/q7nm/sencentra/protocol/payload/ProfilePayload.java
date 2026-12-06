package io.github.q7nm.sencentra.protocol.payload;

import org.jspecify.annotations.Nullable;

import tools.jackson.databind.JsonNode;

import io.github.q7nm.sencentra.config.ProfileLimits;
import io.github.q7nm.sencentra.protocol.PacketType;

public record ProfilePayload(byte[] ciphertext, byte[] signature) {

    public static final int MAX_CIPHERTEXT = ProfileLimits.MAX_CIPHERTEXT_BYTES;
    private static final int QUERY_CIPHERTEXT = 30;
    private static final int FRAME_OVERHEAD = 4096;

    public ProfilePayload {
        if (ciphertext == null || ciphertext.length < QUERY_CIPHERTEXT || ciphertext.length > MAX_CIPHERTEXT
                || signature == null || signature.length != 64)
            throw new IllegalArgumentException("Invalid profile payload");
        ciphertext = ciphertext.clone();
        signature = signature.clone();
    }

    public static boolean handles(PacketType type) {
        return type == PacketType.PROFILE_QUERY || type == PacketType.PROFILE_RESULT;
    }

    public static int frameBudgetBytes(PacketType type, @Nullable JsonNode payload) {
        if (!handles(type) || payload == null || !payload.isObject() || payload.size() != 2)
            throw new IllegalArgumentException("Invalid profile payload shape");
        int ciphertextBytes = binaryLength(payload.path("ciphertext"), MAX_CIPHERTEXT);
        if (binaryLength(payload.path("signature"), 64) != 64
                || (type == PacketType.PROFILE_QUERY ? ciphertextBytes != QUERY_CIPHERTEXT
                        : ciphertextBytes <= QUERY_CIPHERTEXT))
            throw new IllegalArgumentException("Invalid profile payload size");
        return FRAME_OVERHEAD + 4 * ((ciphertextBytes + 2) / 3) + 88;
    }

    private static int binaryLength(JsonNode node, int limit) {
        int size;
        if (node.isBinary()) {
            byte[] bytes = node.binaryValue();
            size = bytes == null ? 0 : bytes.length;
        } else if (node.isString()) {
            String value = node.stringValue();
            int length = value.length();
            if (length == 0 || length % 4 != 0 || length > 4 * ((limit + 2) / 3))
                throw new IllegalArgumentException("Invalid profile payload encoding");
            size = length / 4 * 3 - (value.endsWith("==") ? 2 : value.endsWith("=") ? 1 : 0);
        } else {
            throw new IllegalArgumentException("Invalid profile payload encoding");
        }
        if (size <= 0 || size > limit)
            throw new IllegalArgumentException("Invalid profile payload size");
        return size;
    }

    @Override
    public byte[] ciphertext() {
        return ciphertext.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }
}
