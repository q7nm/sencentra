package io.github.q7nm.sencentra.protocol.payload.routing;

import io.github.q7nm.sencentra.protocol.RouteRequirements;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

public record RouteRequestPayload(
        String requestId,
        String originId,
        String destinationId,
        int ttl,
        List<String> path,
        RouteRequirements requirements) {

    private static final Pattern NODE_ID_PATTERN = Pattern.compile("[0-9a-f]{64}");

    private static final int MAX_TTL = 32;

    public RouteRequestPayload {
        Objects.requireNonNull(requirements, "Missing route requirements");
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("Request ID must not be empty");
        }

        if (originId == null || !NODE_ID_PATTERN.matcher(originId).matches()) {
            throw new IllegalArgumentException("Invalid origin ID");
        }

        if (destinationId == null
                || !NODE_ID_PATTERN.matcher(destinationId).matches()) {
            throw new IllegalArgumentException("Invalid destination ID");
        }

        if (requirements.excludedNodes().contains(originId)
                || requirements.excludedNodes().contains(destinationId)) {
            throw new IllegalArgumentException("Route endpoint is excluded");
        }

        if (originId.equals(destinationId)) {
            throw new IllegalArgumentException("Origin and destination must differ");
        }

        if (ttl < 1 || ttl > MAX_TTL) {
            throw new IllegalArgumentException("Invalid TTL");
        }

        if (path == null || path.isEmpty() || path.size() > MAX_TTL + 1) {
            throw new IllegalArgumentException("Invalid route path");
        }

        path = List.copyOf(path);

        if (!originId.equals(path.get(0))) {
            throw new IllegalArgumentException("Path must start with origin");
        }

        if (path.stream().anyMatch(id -> id == null || !NODE_ID_PATTERN.matcher(id).matches())) {
            throw new IllegalArgumentException("Path contains invalid node ID");
        }

        if (path.stream().distinct().count() != path.size()) {
            throw new IllegalArgumentException("Path contains a loop");
        }

        if (path.contains(destinationId)) {
            throw new IllegalArgumentException("Destination is already in path");
        }
    }
}