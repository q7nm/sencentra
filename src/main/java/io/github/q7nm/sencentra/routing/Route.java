package io.github.q7nm.sencentra.routing;

import java.util.List;

public record Route(
        String destinationId,
        String nextHopId,
        List<String> path,
        int hopCount,
        long createdAt,
        long expiresAt) {

    public Route {
        if (destinationId == null || destinationId.isBlank()) {
            throw new IllegalArgumentException("Destination ID must not be empty");
        }

        if (nextHopId == null || nextHopId.isBlank()) {
            throw new IllegalArgumentException("Next hop ID must not be empty");
        }

        if (path == null || path.size() < 2) {
            throw new IllegalArgumentException("Route path must contain at least two nodes");
        }

        path = List.copyOf(path);

        if (!destinationId.equals(path.get(path.size() - 1))) {
            throw new IllegalArgumentException("Route destination does not match path");
        }

        if (!nextHopId.equals(path.get(1))) {
            throw new IllegalArgumentException("Next hop does not match path");
        }

        if (hopCount != path.size() - 1) {
            throw new IllegalArgumentException("Invalid hop count");
        }

        if (createdAt < 0 || expiresAt < 0) {
            throw new IllegalArgumentException("Invalid route lifetime");
        }

        requireDistinctNodes(path);
    }

    static void requireForwardPath(List<String> path, String destinationId) {
        if (path == null || path.size() < 2 || path.size() > 33) {
            throw new IllegalArgumentException("Invalid route path");
        }

        requireDistinctNodes(path);

        if (!destinationId.equals(path.getLast())) {
            throw new IllegalArgumentException("Invalid route destination");
        }
    }

    private static void requireDistinctNodes(List<String> path) {
        if (path.stream().anyMatch(id -> id == null || id.isBlank())) {
            throw new IllegalArgumentException("Route contains invalid node ID");
        }

        if (path.stream().distinct().count() != path.size()) {
            throw new IllegalArgumentException("Route contains a loop");
        }
    }

    public boolean isExpired() {
        return System.currentTimeMillis() >= expiresAt;
    }
}