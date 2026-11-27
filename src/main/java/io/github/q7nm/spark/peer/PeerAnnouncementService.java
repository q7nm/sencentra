package io.github.q7nm.spark.peer;

import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.model.PeerAddress;
import io.github.q7nm.spark.model.PeerInfo;
import io.github.q7nm.spark.protocol.PeerAnnouncePayload;
import io.github.q7nm.spark.storage.PeerStorage;

import java.security.MessageDigest;
import java.util.HexFormat;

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

    public void processAnnouncement(PeerAnnouncePayload payload)
            throws Exception {

        if (payload == null) {
            throw new IllegalArgumentException("Payload must not be null");
        }

        if (localIdentity.nodeId().equals(payload.nodeId())) {
            throw new SecurityException("Cannot register local node as remote peer");
        }

        byte[] calculatedHash = MessageDigest.getInstance("SHA-256")
                .digest(payload.publicKey());

        String calculatedNodeId = HexFormat.of().formatHex(calculatedHash);

        if (!calculatedNodeId.equals(payload.nodeId())) {
            throw new SecurityException("Node ID does not match public key");
        }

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
    }
}