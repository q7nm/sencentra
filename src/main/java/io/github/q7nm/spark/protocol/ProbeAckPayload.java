package io.github.q7nm.spark.protocol;

public record ProbeAckPayload(String probeId, long acknowledgedAt, RouteRequirements requirements) {

    public ProbeAckPayload {
        requirements = requirements == null ? RouteRequirements.TEXT : requirements;
        if (probeId == null || probeId.isBlank()) {
            throw new IllegalArgumentException("Probe ID must not be empty");
        }

        if (acknowledgedAt < 0) {
            throw new IllegalArgumentException("Invalid acknowledgment timestamp");
        }
    }
}
