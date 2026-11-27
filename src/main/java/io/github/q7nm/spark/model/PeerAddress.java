
package io.github.q7nm.spark.model;

public record PeerAddress(
        String nodeId,
        String host,
        int port,
        Long lastSuccessful) {

    public PeerAddress {
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("Node ID must not be empty");
        }

        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Host must not be empty");
        }

        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid port");
        }
    }
}
