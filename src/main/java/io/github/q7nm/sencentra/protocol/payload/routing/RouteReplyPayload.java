package io.github.q7nm.sencentra.protocol.payload.routing;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.RouteRequirements;

import java.util.List;
import java.util.Objects;

public record RouteReplyPayload(
        String requestId,
        String originId,
        String destinationId,
        List<String> path,
        RouteRequirements requirements) {

    private static final int MAX_TTL = 32;

    public RouteReplyPayload {
        Objects.requireNonNull(requirements, "Missing route requirements");
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("Request ID must not be empty");
        }

        if (originId == null || !NodeIdentity.isCanonicalId(originId)) {
            throw new IllegalArgumentException("Invalid origin ID");
        }

        if (destinationId == null
                || !NodeIdentity.isCanonicalId(destinationId)) {
            throw new IllegalArgumentException("Invalid destination ID");
        }

        if (requirements.excludedNodes().contains(originId)
                || requirements.excludedNodes().contains(destinationId)) {
            throw new IllegalArgumentException("Route endpoint is excluded");
        }

        if (originId.equals(destinationId)) {
            throw new IllegalArgumentException("Origin and destination must differ");
        }

        if (path == null || path.size() < 2 || path.size() > MAX_TTL + 1) {
            throw new IllegalArgumentException("Invalid route path");
        }

        path = List.copyOf(path);

        if (!originId.equals(path.get(0))) {
            throw new IllegalArgumentException("Path must start with origin");
        }

        if (!destinationId.equals(path.get(path.size() - 1))) {
            throw new IllegalArgumentException("Path must end with destination");
        }

        if (path.stream().anyMatch(id -> id == null || !NodeIdentity.isCanonicalId(id))) {
            throw new IllegalArgumentException("Path contains invalid node ID");
        }

        if (path.stream().distinct().count() != path.size()) {
            throw new IllegalArgumentException("Path contains a loop");
        }
    }
}