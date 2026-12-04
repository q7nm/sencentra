package io.github.q7nm.sencentra.peer;

public record PeerInfo(
        String nodeId,
        byte[] publicKey,
        String displayName,
        String nickname,
        long firstSeen,
        long lastSeen) {

    public PeerInfo {
        publicKey = publicKey.clone();

        if (displayName != null && displayName.length() > 64) {
            throw new IllegalArgumentException("Display name is too long");
        }

        if (nickname != null && nickname.length() > 64) {
            throw new IllegalArgumentException("Nickname is too long");
        }
    }

    public PeerInfo(
            String nodeId,
            byte[] publicKey,
            String displayName,
            long firstSeen,
            long lastSeen) {
        this(nodeId, publicKey, displayName, null, firstSeen, lastSeen);
    }

    @Override
    public byte[] publicKey() {
        return publicKey.clone();
    }
}
