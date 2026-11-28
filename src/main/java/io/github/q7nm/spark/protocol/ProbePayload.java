package io.github.q7nm.spark.protocol;

public record ProbePayload(String probeId, long createdAt, RouteRequirements requirements) {

    public ProbePayload {
        requirements = requirements == null ? RouteRequirements.TEXT : requirements;
        if (probeId == null || probeId.isBlank()) {
            throw new IllegalArgumentException("Probe ID must not be empty");
        }

        if (createdAt < 0) {
            throw new IllegalArgumentException("Invalid creation timestamp");
        }
    }
}
