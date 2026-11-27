package io.github.q7nm.spark.model;

public record PeerInfo(
        String nodeId,
        byte[] publicKey,
        String displayName,
        long firstSeen,
        long lastSeen
) {

    public PeerInfo {
        publicKey = publicKey.clone();
    }

    @Override
    public byte[] publicKey() {
        return publicKey.clone();
    }
}
