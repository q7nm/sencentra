package io.github.q7nm.spark.protocol;

import java.util.regex.Pattern;

public record PeerAnnouncePayload(
        String nodeId,
        byte[] publicKey,
        String displayName,
        String host,
        int port) {

    private static final Pattern NODE_ID_PATTERN = Pattern.compile("[0-9a-f]{64}");

    public PeerAnnouncePayload {
        if (nodeId == null || !NODE_ID_PATTERN.matcher(nodeId).matches()) {
            throw new IllegalArgumentException("Invalid node ID");
        }

        if (publicKey == null || publicKey.length == 0 || publicKey.length > 256) {
            throw new IllegalArgumentException("Invalid public key");
        }

        if (displayName != null && displayName.length() > 64) {
            throw new IllegalArgumentException("Display name is too long");
        }

        if (host == null || host.isBlank() || host.length() > 255) {
            throw new IllegalArgumentException("Invalid host");
        }

        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid port");
        }

        publicKey = publicKey.clone();
    }

    @Override
    public byte[] publicKey() {
        return publicKey.clone();
    }
}