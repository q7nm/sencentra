package io.github.q7nm.spark.routing;

import io.github.q7nm.spark.protocol.RouteRequirements;

public final class RelayPolicy {

    public static final long DEFAULT_FILE_BYTES = 100L * 1024 * 1024;
    private volatile long maxFileBytes;

    public RelayPolicy(long maxFileBytes) {
        setMaxFileBytes(maxFileBytes);
    }

    public long getMaxFileBytes() {
        return maxFileBytes;
    }

    public void setMaxFileBytes(long bytes) {
        if (bytes < 0 || bytes > RouteRequirements.MAX_FILE_BYTES) {
            throw new IllegalArgumentException("Invalid relay file limit");
        }
        maxFileBytes = bytes;
    }

    public boolean allows(String nodeId, RouteRequirements requirements) {
        return requirements.permitsRelay(nodeId, maxFileBytes);
    }
}
