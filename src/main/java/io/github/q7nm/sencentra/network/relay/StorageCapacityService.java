package io.github.q7nm.sencentra.network.relay;

import io.github.q7nm.sencentra.protocol.JsonDecoding;

import io.github.q7nm.sencentra.network.transport.PeerConnection;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.storage.StorageCapacityPayload;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.PublicKey;
import java.security.Signature;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class StorageCapacityService {

    private final NodeIdentity identity;
    private final PeerManager peers;
    private final ObjectMapper mapper;
    private final RelayStorage storage;
    private final RelayUploadService uploads;
    private final RelayDownloadService downloads;
    private final RelayReceiptService receipts;
    private final ConcurrentHashMap<String, Pending> pending = new ConcurrentHashMap<>();

    public StorageCapacityService(NodeIdentity identity, PeerManager peers,
            ObjectMapper mapper, RelayStorage storage) {
        this.identity = identity;
        this.peers = peers;
        this.mapper = mapper;
        this.storage = storage;
        this.uploads = new RelayUploadService(identity, peers, mapper, storage);
        this.downloads = new RelayDownloadService(identity, peers, mapper, storage);
        this.receipts = new RelayReceiptService(identity, peers, mapper, storage);
    }

    public RelayUploadService uploads() {
        return uploads;
    }

    public RelayDownloadService downloads() {
        return downloads;
    }

    public RelayReceiptService receipts() {
        return receipts;
    }

    public CompletableFuture<StorageCapacityPayload> query(String peerId) {
        var connection = peers.getConnection(peerId).orElse(null);
        if (connection == null)
            return CompletableFuture.failedFuture(
                    new IOException("Storage query requires a directly connected peer"));

        String id = UUID.randomUUID().toString();
        var result = new CompletableFuture<StorageCapacityPayload>();
        var request = new Pending(peerId, result);
        synchronized (pending) {
            if (pending.size() >= 128)
                return CompletableFuture.failedFuture(
                        new IOException("Too many pending storage queries"));
            pending.put(id, request);
        }
        result.orTimeout(5, TimeUnit.SECONDS).whenComplete((value, error) -> pending.remove(id, request));
        try {
            connection.send(new Packet(PacketType.STORAGE_QUERY, identity.nodeId(), peerId,
                    id, 0, List.of(), 0, null));
        } catch (IOException | RuntimeException exception) {
            result.completeExceptionally(exception);
        }
        return result;
    }

    public void handle(Packet packet, String peerId, PeerConnection connection,
            PublicKey peerKey) throws Exception {
        if (!peerId.equals(packet.sourceId()) || !identity.nodeId().equals(packet.destinationId())
                || packet.requestId() == null || !packet.path().isEmpty()
                || packet.ttl() != 0 || packet.hopIndex() != 0) {
            throw new SecurityException("Invalid storage capacity packet");
        }

        if (packet.type() == PacketType.STORAGE_UPLOAD || packet.type() == PacketType.STORAGE_UPLOAD_RESULT) {
            uploads.handle(packet, peerId, connection, peerKey);
            return;
        }

        if (packet.type() == PacketType.STORAGE_DOWNLOAD || packet.type() == PacketType.STORAGE_DOWNLOAD_RESULT) {
            downloads.handle(packet, peerId, connection, peerKey);
            return;
        }

        if (packet.type() == PacketType.STORAGE_RECEIPT || packet.type() == PacketType.STORAGE_RECEIPT_RESULT) {
            receipts.handle(packet, peerId, connection, peerKey);
            return;
        }

        if (packet.type() == PacketType.STORAGE_QUERY) {
            var capacity = storage.capacityFor(peerId);
            long retention = RelayStorage.MAX_RETENTION_MILLIS;
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(identity.keyPair().getPrivate());
            signer.update(signedData(identity.nodeId(), peerId, packet.requestId(),
                    capacity.available(), capacity.fileAvailable(), capacity.availableSlots(), retention));
            var response = new StorageCapacityPayload(capacity.available(), capacity.fileAvailable(),
                    capacity.availableSlots(), retention, signer.sign());
            connection.send(new Packet(PacketType.STORAGE_CAPACITY, identity.nodeId(), peerId,
                    packet.requestId(), 0, List.of(), 0, mapper.valueToTree(response)));
            return;
        }

        Pending request = pending.get(packet.requestId());
        if (request == null || !request.peerId().equals(peerId))
            return;
        var response = JsonDecoding.tree(mapper, packet.payload(), StorageCapacityPayload.class);
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(peerKey);
        verifier.update(signedData(peerId, identity.nodeId(), packet.requestId(),
                response.availableBytes(), response.availableFileBytes(),
                response.availableSlots(), response.maxRetentionMillis()));
        if (!verifier.verify(response.signature())) {
            throw new SecurityException("Invalid storage capacity signature");
        }
        request.future().complete(response);
    }

    private static byte[] signedData(String source, String destination, String id,
            long bytes, long fileBytes, int slots, long retention) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SENCENTRA-STORAGE-CAPACITY-V1");
            out.writeUTF(source);
            out.writeUTF(destination);
            out.writeUTF(id);
            out.writeLong(bytes);
            out.writeLong(fileBytes);
            out.writeInt(slots);
            out.writeLong(retention);
        }
        return buffer.toByteArray();
    }

    private record Pending(String peerId, CompletableFuture<StorageCapacityPayload> future) {
    }
}
