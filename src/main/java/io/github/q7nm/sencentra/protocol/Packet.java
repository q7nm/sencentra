package io.github.q7nm.sencentra.protocol;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import tools.jackson.databind.JsonNode;

import java.util.List;
import io.github.q7nm.sencentra.config.NetworkLimits;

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

        if (sourceId == null || !NodeIdentity.isCanonicalId(sourceId)
                || (destinationId != null && !NodeIdentity.isCanonicalId(destinationId))) {
            throw new IllegalArgumentException("Invalid packet identity");
        }

        if (requestId != null && (requestId.isBlank()
                || requestId.length() > NetworkLimits.MAX_REQUEST_ID_LENGTH)) {
            throw new IllegalArgumentException("Invalid packet request ID");
        }

        if (ttl < 0 || ttl > NetworkLimits.MAX_HOPS) {
            throw new IllegalArgumentException("Invalid packet TTL");
        }

        if (hopIndex < 0 || hopIndex > NetworkLimits.MAX_HOPS) {
            throw new IllegalArgumentException("Invalid packet hop index");
        }

        path = path == null ? List.of() : List.copyOf(path);
        if (path.size() > NetworkLimits.MAX_HOPS + 1
                || path.stream().anyMatch(id -> !NodeIdentity.isCanonicalId(id))) {
            throw new IllegalArgumentException("Invalid packet path");
        }
    }
}
