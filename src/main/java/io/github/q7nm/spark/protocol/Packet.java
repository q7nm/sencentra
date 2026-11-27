package io.github.q7nm.spark.protocol;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

public record Packet(
        PacketType type,
        String sourceId,
        String destinationId,
        String requestId,
        int ttl,
        List<String> path,
        int hopIndex,
        JsonNode payload) {

    public Packet {
        if (type == null) {
            throw new IllegalArgumentException("Packet type must not be null");
        }

        if (ttl < 0) {
            throw new IllegalArgumentException("TTL must not be negative");
        }

        if (hopIndex < 0) {
            throw new IllegalArgumentException("Hop index must not be negative");
        }

        path = path == null ? List.of() : List.copyOf(path);
    }
}
