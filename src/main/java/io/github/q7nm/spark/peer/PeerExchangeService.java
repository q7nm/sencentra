package io.github.q7nm.spark.peer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.protocol.Packet;
import io.github.q7nm.spark.protocol.PacketType;
import io.github.q7nm.spark.protocol.PeerAnnouncePayload;
import io.github.q7nm.spark.protocol.PeerListPayload;

import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;

public class PeerExchangeService {

    private final NodeIdentity localIdentity;
    private final PeerAnnouncementService announcementService;
    private final ObjectMapper objectMapper;

    public PeerExchangeService(
            NodeIdentity localIdentity,
            PeerAnnouncementService announcementService,
            ObjectMapper objectMapper) {
        if (localIdentity == null
                || announcementService == null
                || objectMapper == null) {
            throw new IllegalArgumentException("Dependencies must not be null");
        }

        this.localIdentity = localIdentity;
        this.announcementService = announcementService;
        this.objectMapper = objectMapper;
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

    public List<Packet> createPeerListPackets(String destinationId) throws Exception {
        List<PeerAnnouncePayload> announcements = announcementService.createKnownAnnouncements();
        List<Packet> packets = new ArrayList<>();
        for (int start = 0; start < announcements.size(); start += PeerListPayload.MAX_PEERS) {
            int end = Math.min(start + PeerListPayload.MAX_PEERS, announcements.size());
            PeerListPayload payload = new PeerListPayload(announcements.subList(start, end));
            packets.add(new Packet(
                    PacketType.PEER_LIST,
                    localIdentity.nodeId(),
                    destinationId,
                    null,
                    0,
                    List.of(),
                    0,
                    objectMapper.valueToTree(payload)));
        }
        return List.copyOf(packets);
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

        PeerAnnouncePayload announcement = objectMapper.treeToValue(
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

        PeerListPayload payload = objectMapper.treeToValue(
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
