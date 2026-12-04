package io.github.q7nm.sencentra.peer;

public record PeerAddress(
        String nodeId,
        String host,
        int port,
        Long lastSuccessful,
        long announcedAt,
        byte[] signature) {

    public static final long ADDRESS_TTL_MILLIS = 7L * 24 * 60 * 60 * 1000;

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

        signature = signature == null ? null : signature.clone();
    }

    public PeerAddress(
            String nodeId,
            String host,
            int port,
            Long lastSuccessful) {
        this(nodeId, host, port, lastSuccessful, 0, null);
    }

    @Override
    public byte[] signature() {
        return signature == null ? null : signature.clone();
    }
}
