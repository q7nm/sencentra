package io.github.q7nm.sencentra.network.discovery;

public record LanPeer(String nodeId, String host, int port, long announcedAt, long seenAt) {
}
