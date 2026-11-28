package io.github.q7nm.spark.protocol.payload.routing;

import io.github.q7nm.spark.protocol.RouteRequirements;

public record ProbePayload(String probeId, long createdAt, RouteRequirements requirements) {

    public ProbePayload {
        java.util.Objects.requireNonNull(requirements, "Missing route requirements");
        if (probeId == null || probeId.isBlank()) {
            throw new IllegalArgumentException("Probe ID must not be empty");
        }

        if (createdAt < 0) {
            throw new IllegalArgumentException("Invalid creation timestamp");
        }
    }
}
