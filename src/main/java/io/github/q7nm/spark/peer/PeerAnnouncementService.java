package io.github.q7nm.spark.peer;

import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.model.PeerAddress;
import io.github.q7nm.spark.model.PeerInfo;
import io.github.q7nm.spark.protocol.PeerAnnouncePayload;
import io.github.q7nm.spark.protocol.PeerListPayload;
import io.github.q7nm.spark.storage.PeerStorage;

import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

public class PeerAnnouncementService {

    private final NodeIdentity localIdentity;
    private final PeerStorage peerStorage;
    private final String localHost;
    private final int localPort;
    private final String displayName;

    public PeerAnnouncementService(
            NodeIdentity localIdentity,
            PeerStorage peerStorage,
            String localHost,
            int localPort,
            String displayName) {
        if (localIdentity == null || peerStorage == null) {
            throw new IllegalArgumentException("Identity and storage must not be null");
        }

        if (localHost == null || localHost.isBlank()) {
            throw new IllegalArgumentException("Local host must not be empty");
        }

        if (localPort < 1 || localPort > 65535) {
            throw new IllegalArgumentException("Invalid local port");
        }

        this.localIdentity = localIdentity;
        this.peerStorage = peerStorage;
        this.localHost = localHost;
        this.localPort = localPort;
        this.displayName = displayName;
    }

    public PeerAnnouncePayload createAnnouncement() {
        return new PeerAnnouncePayload(
                localIdentity.nodeId(),
                localIdentity.keyPair().getPublic().getEncoded(),
                displayName,
                localHost,
                localPort);
    }

    public List<PeerAnnouncePayload> createKnownAnnouncements()
            throws SQLException {

        List<PeerAnnouncePayload> announcements = new ArrayList<>();
        Set<String> includedIds = new HashSet<>();

        PeerAnnouncePayload localAnnouncement = createAnnouncement();
        announcements.add(localAnnouncement);
        includedIds.add(localAnnouncement.nodeId());

        for (PeerInfo peer : peerStorage.findAllPeers()) {
            if (announcements.size() >= PeerListPayload.MAX_PEERS) {
                break;
            }

            if (!includedIds.add(peer.nodeId())) {
                continue;
            }

            List<PeerAddress> addresses = peerStorage.findAddresses(peer.nodeId());

            if (addresses.isEmpty()) {
                continue;
            }

            PeerAddress address = addresses.get(0);

            announcements.add(new PeerAnnouncePayload(
                    peer.nodeId(),
                    peer.publicKey(),
                    peer.displayName(),
                    address.host(),
                    address.port()));
        }

        return List.copyOf(announcements);
    }

    public boolean processAnnouncement(PeerAnnouncePayload payload)
            throws Exception {

        if (payload == null) {
            throw new IllegalArgumentException("Payload must not be null");
        }

        if (localIdentity.nodeId().equals(payload.nodeId())) {
            return false;
        }

        byte[] calculatedHash = MessageDigest.getInstance("SHA-256")
                .digest(payload.publicKey());

        String calculatedNodeId = HexFormat.of().formatHex(calculatedHash);

        if (!calculatedNodeId.equals(payload.nodeId())) {
            throw new SecurityException("Node ID does not match public key");
        }

        boolean newPeer = peerStorage.findPeerById(payload.nodeId()).isEmpty();

        List<PeerAddress> existingAddresses = peerStorage.findAddresses(payload.nodeId());

        boolean newAddress = existingAddresses.stream().noneMatch(address ->
                address.host().equals(payload.host())
                        && address.port() == payload.port());

        long currentTime = System.currentTimeMillis();

        PeerInfo peerInfo = new PeerInfo(
                payload.nodeId(),
                payload.publicKey(),
                payload.displayName(),
                currentTime,
                currentTime);

        PeerAddress peerAddress = new PeerAddress(
                payload.nodeId(),
                payload.host(),
                payload.port(),
                null);

        peerStorage.savePeer(peerInfo);
        peerStorage.saveAddress(peerAddress);

        return newPeer || newAddress;
    }
}
