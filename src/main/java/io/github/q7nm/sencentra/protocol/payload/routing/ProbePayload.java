package io.github.q7nm.sencentra.protocol.payload.routing;

import java.util.Objects;

import io.github.q7nm.sencentra.protocol.RouteRequirements;

public record ProbePayload(String probeId, long createdAt, RouteRequirements requirements) {

    public ProbePayload {
        Objects.requireNonNull(requirements, "Missing route requirements");
        if (probeId == null || probeId.isBlank()) {
            throw new IllegalArgumentException("Probe ID must not be empty");
        }

        if (createdAt < 0) {
            throw new IllegalArgumentException("Invalid creation timestamp");
        }
    }
}
