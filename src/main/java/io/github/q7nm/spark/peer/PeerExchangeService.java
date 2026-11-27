package io.github.q7nm.spark.peer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.protocol.Packet;
import io.github.q7nm.spark.protocol.PacketType;
import io.github.q7nm.spark.protocol.PeerAnnouncePayload;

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

    public Packet createAnnouncementPacket(String destinationId) {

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

    public void processAnnouncementPacket(
            Packet packet,
            String authenticatedPeerId) throws Exception {

        if (packet == null || packet.type() != PacketType.PEER_ANNOUNCE) {
            throw new IllegalArgumentException("Invalid packet type");
        }

        if (authenticatedPeerId == null || authenticatedPeerId.isBlank()) {
            throw new SecurityException("Peer is not authenticated");
        }

        if (!authenticatedPeerId.equals(packet.sourceId())) {
            throw new SecurityException("Packet source does not match authenticated peer");
        }

        if (!localIdentity.nodeId().equals(packet.destinationId())) {
            throw new SecurityException("Packet is addressed to another node");
        }

        if (packet.payload() == null || packet.payload().isNull()) {
            throw new IllegalArgumentException("Announcement payload is missing");
        }

        PeerAnnouncePayload announcement = objectMapper.treeToValue(
                packet.payload(),
                PeerAnnouncePayload.class);

        if (!authenticatedPeerId.equals(announcement.nodeId())) {
            throw new SecurityException("Announcement identity mismatch");
        }

        announcementService.processAnnouncement(announcement);
    }
}