package io.github.q7nm.sencentra.peer;

import io.github.q7nm.sencentra.protocol.JsonDecoding;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.peer.PeerAnnouncePayload;
import io.github.q7nm.sencentra.protocol.payload.peer.PeerListPayload;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService.PublicBundle;
import io.github.q7nm.sencentra.storage.offline.OfflineKeyStorage;

import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public class PeerExchangeService {

    private final NodeIdentity localIdentity;
    private final PeerAnnouncementService announcementService;
    private final ObjectMapper objectMapper;
    private final OfflineKeyStorage offlineKeys;
    private final PublicBundle localOfflineKey;

    public PeerExchangeService(
            NodeIdentity localIdentity,
            PeerAnnouncementService announcementService,
            ObjectMapper objectMapper,
            OfflineKeyStorage offlineKeys,
            PublicBundle localOfflineKey) {
        if (localIdentity == null
                || announcementService == null
                || objectMapper == null) {
            throw new IllegalArgumentException("Dependencies must not be null");
        }

        this.localIdentity = localIdentity;
        this.announcementService = announcementService;
        this.objectMapper = objectMapper;
        this.offlineKeys = Objects.requireNonNull(offlineKeys);
        this.localOfflineKey = Objects.requireNonNull(localOfflineKey);
    }

    public Packet createAnnouncementPacket(String destinationId)
            throws GeneralSecurityException {
        PeerAnnouncePayload announcement = announcementService.createAnnouncement();

        return new Packet(
                PacketType.PEER_ANNOUNCE,
                localIdentity.nodeId(),
                destinationId,
                null,
                0,
                List.of(),
                0,
                objectMapper.valueToTree(announcement));
    }

    public PeerListSnapshot createPeerListSnapshot() throws Exception {
        List<PeerAnnouncePayload> announcements = announcementService.createKnownAnnouncements();
        List<PublicBundle> bundles = offlineKeys.list().stream()
                .filter(bundle -> !bundle.nodeId().equals(localIdentity.nodeId()))
                .toList();
        return new PeerListSnapshot(announcements, bundles);
    }

    public List<Packet> createPeerListPackets(String destinationId) throws Exception {
        return createPeerListSnapshot().packetsFor(destinationId);
    }

    public final class PeerListSnapshot {
        private final List<PeerAnnouncePayload> announcements;
        private final List<PublicBundle> bundles;

        private PeerListSnapshot(List<PeerAnnouncePayload> announcements, List<PublicBundle> bundles) {
            this.announcements = List.copyOf(announcements);
            this.bundles = List.copyOf(bundles);
        }

        public List<Packet> packetsFor(String destinationId) {
            List<Packet> packets = new ArrayList<>();
            packets.add(createPeerListPacket(destinationId,
                    new PeerListPayload(List.of(), List.of(localOfflineKey))));
            for (int start = 0; start < announcements.size(); start += PeerListPayload.MAX_PEERS) {
                int end = Math.min(start + PeerListPayload.MAX_PEERS, announcements.size());
                PeerListPayload payload = new PeerListPayload(announcements.subList(start, end));
                packets.add(createPeerListPacket(destinationId, payload));
            }
            List<PublicBundle> recipientBundles = bundles.stream()
                    .filter(bundle -> !bundle.nodeId().equals(destinationId))
                    .toList();
            for (int start = 0; start < recipientBundles.size(); start += PeerListPayload.MAX_PEERS) {
                int end = Math.min(start + PeerListPayload.MAX_PEERS, recipientBundles.size());
                packets.add(createPeerListPacket(destinationId,
                        new PeerListPayload(List.of(), recipientBundles.subList(start, end))));
            }
            return List.copyOf(packets);
        }
    }

    private Packet createPeerListPacket(String destinationId, PeerListPayload payload) {
        return new Packet(PacketType.PEER_LIST, localIdentity.nodeId(), destinationId,
                null, 0, List.of(), 0, objectMapper.valueToTree(payload));
    }

    public boolean processAnnouncementPacket(
            Packet packet,
            String authenticatedPeerId) throws Exception {

        if (packet == null || packet.type() != PacketType.PEER_ANNOUNCE) {
            throw new IllegalArgumentException("Invalid packet type");
        }

        validatePacketSender(packet, authenticatedPeerId);

        if (packet.payload() == null || packet.payload().isNull()) {
            throw new IllegalArgumentException("Announcement payload is missing");
        }

        PeerAnnouncePayload announcement = JsonDecoding.tree(objectMapper,
                packet.payload(),
                PeerAnnouncePayload.class);

        if (!authenticatedPeerId.equals(announcement.nodeId())) {
            throw new SecurityException("Announcement identity mismatch");
        }

        return announcementService.processAnnouncement(announcement);
    }

    public List<String> processPeerListPacket(
            Packet packet,
            String authenticatedPeerId) throws Exception {

        if (packet == null || packet.type() != PacketType.PEER_LIST) {
            throw new IllegalArgumentException("Invalid peer list packet");
        }

        validatePacketSender(packet, authenticatedPeerId);

        if (packet.payload() == null || packet.payload().isNull()) {
            throw new IllegalArgumentException("Peer list payload is missing");
        }

        PeerListPayload payload = JsonDecoding.tree(objectMapper,
                packet.payload(),
                PeerListPayload.class);

        List<String> newlyKnownPeers = new ArrayList<>();

        for (PeerAnnouncePayload announcement : payload.peers()) {
            if (localIdentity.nodeId().equals(announcement.nodeId())) {
                continue;
            }

            if (announcementService.processAnnouncement(announcement)) {
                newlyKnownPeers.add(announcement.nodeId());
            }
        }

        for (PublicBundle bundle : payload.offlineKeys()) {
            if (localIdentity.nodeId().equals(bundle.nodeId()))
                continue;
            try {
                if (offlineKeys.remember(bundle) && !newlyKnownPeers.contains(bundle.nodeId())) {
                    newlyKnownPeers.add(bundle.nodeId());
                }
            } catch (GeneralSecurityException | IOException | IllegalArgumentException ignored) {
            }
        }

        return List.copyOf(newlyKnownPeers);
    }

    private void validatePacketSender(
            Packet packet,
            String authenticatedPeerId) {

        if (authenticatedPeerId == null || authenticatedPeerId.isBlank()) {
            throw new SecurityException("Peer is not authenticated");
        }

        if (!authenticatedPeerId.equals(packet.sourceId())) {
            throw new SecurityException("Packet source does not match authenticated peer");
        }

        if (!localIdentity.nodeId().equals(packet.destinationId())) {
            throw new SecurityException("Packet is addressed to another node");
        }
    }
}
