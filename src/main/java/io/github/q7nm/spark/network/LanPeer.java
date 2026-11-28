package io.github.q7nm.spark.network;

public record LanPeer(String nodeId, String host, int port, long announcedAt, long seenAt) {
}
