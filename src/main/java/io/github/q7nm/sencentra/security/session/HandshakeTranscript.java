package io.github.q7nm.sencentra.security.session;

import io.github.q7nm.sencentra.protocol.payload.handshake.HelloPayload;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

public final class HandshakeTranscript {

    private static final byte[] DOMAIN = "SENCENTRA-HANDSHAKE-V1".getBytes(StandardCharsets.UTF_8);

    private HandshakeTranscript() {
    }

    public static byte[] create(
            HelloPayload first,
            HelloPayload second) throws IOException {

        if (first == null || second == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }

        if (first.nodeId().equals(second.nodeId())) {
            throw new IllegalArgumentException("Duplicate node IDs");
        }

        List<HelloPayload> payloads = List.of(first, second).stream()
                .sorted(Comparator
                        .comparing((HelloPayload nonnullValue) -> Objects.requireNonNull(nonnullValue).nodeId()))
                .toList();

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        try (DataOutputStream output = new DataOutputStream(buffer)) {
            writeBytes(output, DOMAIN);

            for (HelloPayload payload : payloads) {
                writeBytes(output, payload.nodeId().getBytes(StandardCharsets.UTF_8));
                writeBytes(output, payload.publicKey());
                writeBytes(output, payload.nonce());
                writeBytes(output, payload.ephemeralPublicKey());
            }
        }

        return buffer.toByteArray();
    }

    private static void writeBytes(DataOutputStream output, byte[] data)
            throws IOException {

        output.writeInt(data.length);
        output.write(data);
    }
}
