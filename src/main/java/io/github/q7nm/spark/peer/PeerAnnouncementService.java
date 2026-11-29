package io.github.q7nm.spark.peer;

import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.config.NetworkLimits;
import io.github.q7nm.spark.protocol.payload.peer.PeerAnnouncePayload;
import io.github.q7nm.spark.storage.directory.PeerStorage;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public class PeerAnnouncementService {

    public static final long ADDRESS_TTL_MILLIS = PeerAddress.ADDRESS_TTL_MILLIS;

    private static final long MAX_CLOCK_SKEW_MILLIS = 5L * 60 * 1000;
    private static final String SIGNATURE_DOMAIN = "SPARK-PEER-ANNOUNCEMENT-V1";

    private final NodeIdentity localIdentity;
    private final PeerStorage peerStorage;
    private final java.util.function.Supplier<List<String>> localHosts;
    private final int localPort;
    private volatile String displayName;

    public PeerAnnouncementService(
            NodeIdentity localIdentity,
            PeerStorage peerStorage,
            java.util.function.Supplier<List<String>> localHosts,
            int localPort,
            String displayName) {
        if (localIdentity == null || peerStorage == null) {
            throw new IllegalArgumentException("Identity and storage must not be null");
        }

        Objects.requireNonNull(localHosts);

        if (localPort < 1 || localPort > 65535) {
            throw new IllegalArgumentException("Invalid local port");
        }

        if (displayName != null && displayName.length() > 64) {
            throw new IllegalArgumentException("Display name is too long");
        }

        this.localIdentity = localIdentity;
        this.peerStorage = peerStorage;
        this.localHosts = localHosts;
        this.localPort = localPort;
        this.displayName = displayName;
    }

    public void setDisplayName(String displayName) {
        if (displayName != null) {
            displayName = displayName.trim();

            if (displayName.isEmpty()) {
                displayName = null;
            }

            if (displayName != null && displayName.length() > 64) {
                throw new IllegalArgumentException("Display name must not exceed 64 characters");
            }
        }

        this.displayName = displayName;
    }

    public PeerAnnouncePayload createAnnouncement() throws GeneralSecurityException {
        return createLocalAnnouncements().stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("No advertised address"));
    }

    private List<PeerAnnouncePayload> createLocalAnnouncements() throws GeneralSecurityException {
        List<PeerAnnouncePayload> announcements = new ArrayList<>();
        long now = System.currentTimeMillis();
        String name = displayName;
        for (String host : localHosts.get()) {
            announcements.add(createAnnouncement(host, now, name));
        }
        return announcements;
    }

    private PeerAnnouncePayload createAnnouncement(String localHost, long announcedAt, String name)
            throws GeneralSecurityException {

        String nodeId = localIdentity.nodeId();
        byte[] publicKey = localIdentity.keyPair().getPublic().getEncoded();
        byte[] signature = signAnnouncement(
                nodeId,
                publicKey,
                name,
                localHost,
                localPort,
                announcedAt);

        return new PeerAnnouncePayload(
                nodeId,
                publicKey,
                name,
                localHost,
                localPort,
                announcedAt,
                signature);
    }

    public synchronized List<PeerAnnouncePayload> createKnownAnnouncements()
            throws SQLException, GeneralSecurityException {

        List<PeerAnnouncePayload> announcements = new ArrayList<>();
        Set<String> includedIds = new HashSet<>();

        announcements.addAll(createLocalAnnouncements());
        includedIds.add(localIdentity.nodeId());

        for (PeerInfo peer : peerStorage.findAllPeers()) {
            if (announcements.size() >= NetworkLimits.MAX_GOSSIP_PEERS) break;
            if (!includedIds.add(peer.nodeId())) {
                continue;
            }

            List<PeerAddress> addresses = peerStorage.findAddresses(peer.nodeId());

            if (addresses.isEmpty()) {
                continue;
            }

            for (PeerAddress address : addresses) {
                if (announcements.size() >= NetworkLimits.MAX_GOSSIP_PEERS) break;
                if (address.signature() == null) continue;
                PeerAnnouncePayload candidate = new PeerAnnouncePayload(
                        peer.nodeId(), peer.publicKey(), peer.displayName(),
                        address.host(), address.port(), address.announcedAt(), address.signature());
                try {
                    verifyAnnouncement(candidate);
                    announcements.add(candidate);
                } catch (GeneralSecurityException | SecurityException ignored) {
                }
            }
        }

        return List.copyOf(announcements);
    }

    public synchronized boolean processAnnouncement(PeerAnnouncePayload payload)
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

        verifyAnnouncement(payload);

        PeerInfo existingPeer = peerStorage.findPeerById(payload.nodeId()).orElse(null);
        boolean newPeer = existingPeer == null;
        if (newPeer && peerStorage.countPeers() >= NetworkLimits.MAX_GOSSIP_PEERS) {
            return false;
        }
        boolean updatedProfile = existingPeer != null
                && !Objects.equals(existingPeer.displayName(), payload.displayName());

        List<PeerAddress> existingAddresses = peerStorage.findAddresses(payload.nodeId());

        long latestAnnouncement = existingAddresses.stream()
                .mapToLong(nonnullValue -> java.util.Objects.requireNonNull(nonnullValue).announcedAt())
                .max()
                .orElse(0);

        PeerAddress existingAddress = existingAddresses.stream()
                .filter(address -> address.host().equals(payload.host())
                        && address.port() == payload.port())
                .findFirst().orElse(null);
        if (existingAddress != null && payload.announcedAt() <= existingAddress.announcedAt()) {
            return false;
        }
        if (updatedProfile && payload.announcedAt() <= latestAnnouncement) return false;

        boolean newAddress = existingAddresses.stream().noneMatch(address ->
                address.host().equals(payload.host())
                        && address.port() == payload.port());

        long currentTime = System.currentTimeMillis();

        PeerInfo peerInfo = new PeerInfo(
                payload.nodeId(),
                payload.publicKey(),
                payload.displayName(),
                null,
                currentTime,
                currentTime);

        PeerAddress peerAddress = new PeerAddress(
                payload.nodeId(),
                payload.host(),
                payload.port(),
                null,
                payload.announcedAt(),
                payload.signature());

        peerStorage.savePeer(peerInfo);
        peerStorage.saveAddress(peerAddress);

        return newPeer || newAddress || updatedProfile;
    }

    private void verifyAnnouncement(PeerAnnouncePayload payload)
            throws GeneralSecurityException {

        long now = System.currentTimeMillis();

        if (payload.announcedAt() > now + MAX_CLOCK_SKEW_MILLIS
                || now - payload.announcedAt() > ADDRESS_TTL_MILLIS) {
            throw new SecurityException("Peer announcement has expired");
        }

        var publicKey = KeyFactory.getInstance("Ed25519").generatePublic(
                new X509EncodedKeySpec(payload.publicKey()));

        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(publicKey);
        verifier.update(createSignedData(
                payload.nodeId(),
                payload.publicKey(),
                payload.displayName(),
                payload.host(),
                payload.port(),
                payload.announcedAt()));

        if (!verifier.verify(payload.signature())) {
            throw new SecurityException("Invalid peer announcement signature");
        }
    }

    private byte[] signAnnouncement(
            String nodeId,
            byte[] publicKey,
            String displayName,
            String host,
            int port,
            long announcedAt) throws GeneralSecurityException {

        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(localIdentity.keyPair().getPrivate());
        signer.update(createSignedData(
                nodeId, publicKey, displayName, host, port, announcedAt));
        return signer.sign();
    }

    private byte[] createSignedData(
            String nodeId,
            byte[] publicKey,
            String displayName,
            String host,
            int port,
            long announcedAt) {

        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();

            try (DataOutputStream output = new DataOutputStream(buffer)) {
                output.writeUTF(SIGNATURE_DOMAIN);
                output.writeUTF(nodeId);
                output.writeInt(publicKey.length);
                output.write(publicKey);
                output.writeBoolean(displayName != null);

                if (displayName != null) {
                    output.writeUTF(displayName);
                }

                output.writeUTF(host);
                output.writeInt(port);
                output.writeLong(announcedAt);
            }

            return buffer.toByteArray();
        } catch (IOException exception) {
            throw new IllegalStateException("Could not encode peer announcement", exception);
        }
    }
}
