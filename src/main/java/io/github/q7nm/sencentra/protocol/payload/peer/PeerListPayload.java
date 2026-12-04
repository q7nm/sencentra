package io.github.q7nm.sencentra.protocol.payload.peer;

import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService.PublicBundle;

import java.util.List;
import java.util.Objects;

public record PeerListPayload(List<PeerAnnouncePayload> peers, List<PublicBundle> offlineKeys) {

    public static final int MAX_PEERS = 100;

    public PeerListPayload(List<PeerAnnouncePayload> peers) {
        this(peers, List.of());
    }

    public PeerListPayload {
        if (peers == null)
            throw new IllegalArgumentException("Missing peer list");
        if (offlineKeys == null)
            throw new IllegalArgumentException("Missing offline key list");
        if (peers.size() > MAX_PEERS || offlineKeys.size() > MAX_PEERS
                || (peers.isEmpty() && offlineKeys.isEmpty())) {
            throw new IllegalArgumentException("Invalid peer list size");
        }

        peers = List.copyOf(peers);
        offlineKeys = List.copyOf(offlineKeys);

        if (peers.stream().map(peer -> new Endpoint(peer.nodeId(), peer.host(), peer.port())).distinct()
                .count() != peers.size()) {
            throw new IllegalArgumentException("Peer list contains duplicates");
        }
        if (offlineKeys.stream().map(nonnullValue -> Objects.requireNonNull(nonnullValue).nodeId()).distinct()
                .count() != offlineKeys.size()) {
            throw new IllegalArgumentException("Offline key list contains duplicates");
        }
    }

    private record Endpoint(String nodeId, String host, int port) {
    }
}
