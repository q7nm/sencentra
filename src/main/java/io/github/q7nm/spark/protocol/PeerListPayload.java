package io.github.q7nm.spark.protocol;

import java.util.List;

public record PeerListPayload(List<PeerAnnouncePayload> peers) {

    public static final int MAX_PEERS = 100;

    public PeerListPayload {
        if (peers == null || peers.isEmpty() || peers.size() > MAX_PEERS) {
            throw new IllegalArgumentException("Invalid peer list size");
        }

        if (peers.stream().anyMatch(peer -> peer == null)) {
            throw new IllegalArgumentException("Peer list contains null entries");
        }

        peers = List.copyOf(peers);

        if (peers.stream().map(peer -> new Endpoint(peer.nodeId(), peer.host(), peer.port())).distinct().count()
                != peers.size()) {
            throw new IllegalArgumentException("Peer list contains duplicates");
        }
    }

    private record Endpoint(String nodeId, String host, int port) {
    }
}
