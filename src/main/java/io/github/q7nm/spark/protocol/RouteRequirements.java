package io.github.q7nm.spark.protocol;

import java.util.List;

public record RouteRequirements(long fileBytes, List<String> excludedNodes) {

    public static final long MAX_FILE_BYTES = 1024L * 1024 * 1024 * 1024;
    public static final RouteRequirements TEXT = new RouteRequirements(0, List.of());

    public RouteRequirements {
        if (fileBytes < 0 || fileBytes > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("Invalid file size");
        }
        excludedNodes = excludedNodes == null ? List.of() : List.copyOf(excludedNodes);
        if (excludedNodes.size() > 32 || excludedNodes.stream()
                .anyMatch(id -> !id.matches("[0-9a-f]{64}"))
                || excludedNodes.stream().distinct().count() != excludedNodes.size()) {
            throw new IllegalArgumentException("Invalid excluded nodes");
        }
        if (fileBytes == 0 && !excludedNodes.isEmpty()) {
            throw new IllegalArgumentException("Text routes cannot have file exclusions");
        }
    }

    public boolean requiresFileRelay() {
        return fileBytes > 0;
    }

    public boolean permitsRelay(String nodeId, long limit) {
        return !requiresFileRelay() || (!excludedNodes.contains(nodeId) && fileBytes <= limit);
    }

    public boolean permitsPath(List<String> path) {
        return path.stream().noneMatch(excludedNodes::contains);
    }
}
