package io.github.q7nm.sencentra.protocol.payload.routing;

import java.util.Objects;

import io.github.q7nm.sencentra.protocol.RouteRequirements;

public record ProbeAckPayload(String probeId, long acknowledgedAt, RouteRequirements requirements) {

    public ProbeAckPayload {
        Objects.requireNonNull(requirements, "Missing route requirements");
        if (probeId == null || probeId.isBlank()) {
            throw new IllegalArgumentException("Probe ID must not be empty");
        }

        if (acknowledgedAt < 0) {
            throw new IllegalArgumentException("Invalid acknowledgment timestamp");
        }
    }
}
