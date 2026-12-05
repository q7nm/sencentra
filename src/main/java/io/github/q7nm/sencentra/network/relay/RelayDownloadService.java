package io.github.q7nm.sencentra.network.relay;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.protocol.JsonDecoding;

import io.github.q7nm.sencentra.network.transport.PeerConnection;

import tools.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.PublicKey;
import java.security.Signature;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class RelayDownloadService {

    private static final long REQUEST_LIFETIME = 30_000;
    private static final long CLOCK_TOLERANCE = 5_000;
    private static final int MAX_PENDING = 32;

    public enum Operation {
        LIST, FETCH
    }

    public record Request(Operation operation, String objectId, int index,
            long expiresAt, byte[] signature) {
    }

    public record Reply(Operation operation, String objectId, int index,
            List<RelayStorage.StoredObject> objects, byte[] ciphertext, byte[] signature) {
    }

    private record Pending(String peerId, Request request, CompletableFuture<Reply> future) {
    }

    private final NodeIdentity identity;
    private final PeerManager peers;
    private final ObjectMapper mapper;
    private final RelayStorage storage;
    private final ConcurrentHashMap<String, Pending> pending = new ConcurrentHashMap<>();

    public RelayDownloadService(NodeIdentity identity, PeerManager peers, ObjectMapper mapper,
            RelayStorage storage) {
        this.identity = identity;
        this.peers = peers;
        this.mapper = mapper;
        this.storage = storage;
    }

    public CompletableFuture<List<RelayStorage.StoredObject>> list(String relayId, String afterId) {
        return request(relayId, Operation.LIST, afterId, 0)
                .thenApply(reply -> List.copyOf(reply.objects()));
    }

    public CompletableFuture<Optional<byte[]>> fetch(String relayId, String reservationId, int index) {
        return request(relayId, Operation.FETCH, reservationId, index)
                .thenApply(reply -> Optional.ofNullable(reply.ciphertext()));
    }

    private CompletableFuture<Reply> request(String relayId, Operation operation, String objectId, int index) {
        var connection = peers.getConnection(relayId).orElse(null);
        if (connection == null || connection.isClosed()) {
            return CompletableFuture.failedFuture(new IOException("Relay is not connected"));
        }
        String id = UUID.randomUUID().toString();
        var result = new CompletableFuture<Reply>();
        var unsigned = new Request(operation, objectId, index,
                System.currentTimeMillis() + REQUEST_LIFETIME, null);
        var entry = new Pending(relayId, unsigned, result);
        synchronized (pending) {
            if (pending.size() >= MAX_PENDING) {
                return CompletableFuture.failedFuture(new IOException("Too many pending relay downloads"));
            }
            pending.put(id, entry);
        }
        result.orTimeout(10, TimeUnit.SECONDS).whenComplete((value, error) -> pending.remove(id, entry));
        try {
            validate(unsigned);
            var signed = new Request(operation, objectId, index, unsigned.expiresAt(),
                    sign(requestData(identity.nodeId(), relayId, id, unsigned)));
            connection.send(new Packet(PacketType.STORAGE_DOWNLOAD, identity.nodeId(), relayId,
                    id, 0, List.of(), 0, mapper.valueToTree(signed)));
        } catch (Exception exception) {
            result.completeExceptionally(exception);
        }
        return result;
    }

    public void handle(Packet packet, String peerId, PeerConnection connection,
            PublicKey peerKey) throws Exception {
        if (!peerId.equals(packet.sourceId()) || !identity.nodeId().equals(packet.destinationId())
                || packet.requestId() == null || !packet.path().isEmpty()
                || packet.ttl() != 0 || packet.hopIndex() != 0) {
            throw new SecurityException("Invalid relay download packet");
        }
        validateUuid(packet.requestId());
        if (packet.type() == PacketType.STORAGE_DOWNLOAD_RESULT) {
            var entry = pending.get(packet.requestId());
            if (entry == null || !entry.peerId().equals(peerId))
                return;
            var reply = JsonDecoding.tree(mapper, packet.payload(), Reply.class);
            validateReply(entry.request(), reply);
            if (!verify(peerKey, replyData(peerId, identity.nodeId(), packet.requestId(), reply),
                    reply.signature())) {
                throw new SecurityException("Invalid relay download signature");
            }
            entry.future().complete(reply);
            return;
        }
        if (packet.type() != PacketType.STORAGE_DOWNLOAD) {
            throw new IllegalArgumentException("Invalid relay download type");
        }
        var request = JsonDecoding.tree(mapper, packet.payload(), Request.class);
        validate(request);
        long now = System.currentTimeMillis();
        if (request.expiresAt() <= now || request.expiresAt() > now + REQUEST_LIFETIME + CLOCK_TOLERANCE
                || !verify(peerKey, requestData(peerId, identity.nodeId(), packet.requestId(), request),
                        request.signature())) {
            throw new SecurityException("Invalid or expired relay download request");
        }
        List<RelayStorage.StoredObject> objects = request.operation() == Operation.LIST
                ? storage.listForRecipient(peerId, request.objectId())
                : List.of();
        byte[] ciphertext = request.operation() == Operation.FETCH
                ? storage.readChunk(peerId, request.objectId(), request.index()).orElse(null)
                : null;
        var unsigned = new Reply(request.operation(), request.objectId(), request.index(),
                objects, ciphertext, null);
        var reply = new Reply(unsigned.operation(), unsigned.objectId(), unsigned.index(),
                objects, ciphertext, sign(replyData(identity.nodeId(), peerId, packet.requestId(), unsigned)));
        connection.send(new Packet(PacketType.STORAGE_DOWNLOAD_RESULT, identity.nodeId(), peerId,
                packet.requestId(), 0, List.of(), 0, mapper.valueToTree(reply)));
    }

    private static void validate(Request request) {
        if (request == null || request.operation() == null) {
            throw new IllegalArgumentException("Invalid download request");
        }
        if (request.operation() == Operation.LIST) {
            if (request.objectId() != null)
                validateUuid(request.objectId());
            if (request.index() != 0)
                throw new IllegalArgumentException("Invalid list request");
        } else {
            validateUuid(request.objectId());
            if (request.index() < 0 || request.index() >= RelayStorage.MAX_CHUNKS) {
                throw new IllegalArgumentException("Invalid chunk index");
            }
        }
    }

    private static void validateReply(Request request, Reply reply) {
        if (reply == null || reply.operation() != request.operation()
                || !Objects.equals(reply.objectId(), request.objectId())
                || reply.index() != request.index() || reply.objects() == null
                || reply.objects().size() > RelayStorage.DOWNLOAD_PAGE_SIZE) {
            throw new SecurityException("Unexpected download response");
        }
        if (request.operation() == Operation.LIST) {
            if (reply.ciphertext() != null)
                throw new SecurityException("Unexpected ciphertext");
            String previous = request.objectId() == null ? "" : request.objectId();
            for (var object : reply.objects()) {
                if (object == null || object.id().compareTo(previous) <= 0) {
                    throw new SecurityException("Invalid object listing");
                }
                previous = object.id();
            }
        } else if (!reply.objects().isEmpty() || (reply.ciphertext() != null
                && (reply.ciphertext().length == 0
                        || reply.ciphertext().length > RelayStorage.MAX_CHUNK_BYTES))) {
            throw new SecurityException("Invalid chunk response");
        }
    }

    private static void validateUuid(String value) {
        if (value == null || !CanonicalUuid.matchesParsed(value)) {
            throw new IllegalArgumentException("Invalid download UUID");
        }
    }

    private byte[] sign(byte[] data) throws Exception {
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(identity.keyPair().getPrivate());
        signature.update(data);
        return signature.sign();
    }

    private static boolean verify(PublicKey key, byte[] data, byte[] signed) throws Exception {
        if (signed == null || signed.length != 64)
            return false;
        Signature signature = Signature.getInstance("Ed25519");
        signature.initVerify(key);
        signature.update(data);
        return signature.verify(signed);
    }

    private static void writeHeader(DataOutputStream out, String domain, String source,
            String destination, String requestId, Operation operation, String objectId,
            int index) throws IOException {
        out.writeUTF(domain);
        out.writeUTF(source);
        out.writeUTF(destination);
        out.writeUTF(requestId);
        out.writeUTF(operation.name());
        out.writeUTF(objectId == null ? "" : objectId);
        out.writeInt(index);
    }

    private static byte[] requestData(String source, String destination, String requestId,
            Request request) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            writeHeader(out, "SENCENTRA-RELAY-DOWNLOAD-V1", source, destination, requestId,
                    request.operation(), request.objectId(), request.index());
            out.writeLong(request.expiresAt());
        }
        return buffer.toByteArray();
    }

    private static byte[] replyData(String source, String destination, String requestId,
            Reply reply) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            writeHeader(out, "SENCENTRA-RELAY-DOWNLOAD-RESULT-V1", source, destination, requestId,
                    reply.operation(), reply.objectId(), reply.index());
            out.writeInt(reply.objects().size());
            for (var object : reply.objects()) {
                out.writeUTF(object.id());
                out.writeUTF(object.ownerId());
                out.writeUTF(object.kind().name());
                out.writeLong(object.bytes());
                out.writeInt(object.chunkCount());
                out.writeLong(object.expiresAt());
            }
            byte[] chunk = reply.ciphertext();
            out.writeInt(chunk == null ? 0 : chunk.length);
            if (chunk != null)
                out.write(chunk);
        }
        return buffer.toByteArray();
    }
}
