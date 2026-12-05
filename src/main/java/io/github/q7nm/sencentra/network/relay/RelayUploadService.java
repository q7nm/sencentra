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
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class RelayUploadService {

    private static final long REQUEST_LIFETIME = 30_000;
    private static final long CLOCK_TOLERANCE = 5_000;
    private static final int MAX_SEEN = 8192;
    private static final int MAX_PENDING = 128;

    public enum Operation {
        RESERVE, APPEND, COMMIT, CANCEL
    }

    public record Command(Operation operation, String reservationId, String recipientId,
            RelayStorage.Kind kind, long bytes, long retentionMillis, int index, byte[] ciphertext,
            long expiresAt, byte[] signature) {
    }

    public record Result(Operation operation, String reservationId, boolean accepted,
            long uploadDeadline, long expiresAt, byte[] signature) {
    }

    private record Pending(String peerId, Operation operation, String reservationId,
            CompletableFuture<Result> future) {
    }

    private final NodeIdentity identity;
    private final PeerManager peers;
    private final ObjectMapper mapper;
    private final RelayStorage storage;
    private final ConcurrentHashMap<String, Pending> pending = new ConcurrentHashMap<>();
    private final HashMap<String, Long> seen = new HashMap<>();

    public RelayUploadService(NodeIdentity identity, PeerManager peers, ObjectMapper mapper,
            RelayStorage storage) {
        this.identity = identity;
        this.peers = peers;
        this.mapper = mapper;
        this.storage = storage;
    }

    public CompletableFuture<Result> reserve(String relayId, String recipientId,
            RelayStorage.Kind kind, long bytes, long retentionMillis) {
        return reserve(relayId, recipientId, kind, bytes, retentionMillis, UUID.randomUUID().toString());
    }

    public CompletableFuture<Result> reserve(String relayId, String recipientId,
            RelayStorage.Kind kind, long bytes, long retentionMillis, String reservationId) {
        return request(relayId, Operation.RESERVE, reservationId,
                recipientId, kind, bytes, retentionMillis, 0, null);
    }

    public CompletableFuture<Result> append(String relayId, String reservationId,
            int index, byte[] ciphertext) {
        return request(relayId, Operation.APPEND, reservationId, null, null, 0, 0,
                index, ciphertext == null ? null : ciphertext.clone());
    }

    public CompletableFuture<Result> commit(String relayId, String reservationId) {
        return request(relayId, Operation.COMMIT, reservationId, null, null, 0, 0, 0, null);
    }

    public CompletableFuture<Result> cancel(String relayId, String reservationId) {
        return request(relayId, Operation.CANCEL, reservationId, null, null, 0, 0, 0, null);
    }

    private CompletableFuture<Result> request(String relayId, Operation operation,
            String reservationId, String recipientId, RelayStorage.Kind kind, long bytes,
            long retentionMillis, int index, byte[] ciphertext) {
        var connection = peers.getConnection(relayId).orElse(null);
        if (connection == null || connection.isClosed()) {
            return CompletableFuture.failedFuture(new IOException("Relay is not connected"));
        }
        String id = UUID.randomUUID().toString();
        var result = new CompletableFuture<Result>();
        var entry = new Pending(relayId, operation, reservationId, result);
        synchronized (pending) {
            if (pending.size() >= MAX_PENDING) {
                return CompletableFuture.failedFuture(new IOException("Too many pending relay requests"));
            }
            pending.put(id, entry);
        }
        result.orTimeout(10, TimeUnit.SECONDS).whenComplete((value, error) -> pending.remove(id, entry));
        try {
            var unsigned = new Command(operation, reservationId, recipientId, kind, bytes,
                    retentionMillis, index, ciphertext, System.currentTimeMillis() + REQUEST_LIFETIME, null);
            validate(unsigned);
            var command = new Command(operation, reservationId, recipientId, kind, bytes,
                    retentionMillis, index, ciphertext, unsigned.expiresAt(),
                    sign(commandData(identity.nodeId(), relayId, id, unsigned)));
            connection.send(new Packet(PacketType.STORAGE_UPLOAD, identity.nodeId(), relayId,
                    id, 0, List.of(), 0, mapper.valueToTree(command)));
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
            throw new SecurityException("Invalid relay upload packet");
        }
        validateUuid(packet.requestId());
        if (packet.type() == PacketType.STORAGE_UPLOAD_RESULT) {
            var entry = pending.get(packet.requestId());
            if (entry == null || !entry.peerId().equals(peerId))
                return;
            var result = JsonDecoding.tree(mapper, packet.payload(), Result.class);
            if (result.operation() != entry.operation()
                    || !entry.reservationId().equals(result.reservationId())
                    || !verify(peerKey, resultData(peerId, identity.nodeId(), packet.requestId(), result),
                            result.signature())) {
                throw new SecurityException("Invalid relay upload result");
            }
            entry.future().complete(result);
            return;
        }
        if (packet.type() != PacketType.STORAGE_UPLOAD) {
            throw new IllegalArgumentException("Invalid relay upload type");
        }
        var command = JsonDecoding.tree(mapper, packet.payload(), Command.class);
        validate(command);
        long now = System.currentTimeMillis();
        if (command.expiresAt() <= now || command.expiresAt() > now + REQUEST_LIFETIME + CLOCK_TOLERANCE
                || !verify(peerKey, commandData(peerId, identity.nodeId(), packet.requestId(), command),
                        command.signature())) {
            throw new SecurityException("Invalid or expired relay upload signature");
        }
        if (!admit(peerId + ":" + packet.requestId(), command.expiresAt(), now)) {
            return;
        }
        boolean accepted;
        long deadline = 0;
        long expires = 0;
        switch (command.operation()) {
            case RESERVE -> {
                var reservation = storage.reserve(peerId, command.recipientId(), command.kind(),
                        command.bytes(), command.retentionMillis(), command.reservationId());
                accepted = reservation.isPresent();
                if (accepted) {
                    deadline = reservation.get().uploadDeadline();
                    expires = reservation.get().expiresAt();
                }
            }
            case APPEND -> accepted = storage.append(peerId, command.reservationId(),
                    command.index(), command.ciphertext());
            case COMMIT -> accepted = storage.commit(peerId, command.reservationId(), identity.nodeId());
            case CANCEL -> accepted = storage.cancelUpload(peerId, command.reservationId());
            default -> throw new IllegalArgumentException("Invalid relay operation");
        }
        var unsigned = new Result(command.operation(), command.reservationId(), accepted, deadline, expires, null);
        var result = new Result(command.operation(), command.reservationId(), accepted, deadline, expires,
                sign(resultData(identity.nodeId(), peerId, packet.requestId(), unsigned)));
        connection.send(new Packet(PacketType.STORAGE_UPLOAD_RESULT, identity.nodeId(), peerId,
                packet.requestId(), 0, List.of(), 0, mapper.valueToTree(result)));
    }

    private synchronized boolean admit(String key, long expiresAt, long now) {
        seen.values().removeIf(expiry -> expiry <= now);
        if (seen.size() >= MAX_SEEN || seen.containsKey(key))
            return false;
        seen.put(key, expiresAt);
        return true;
    }

    private static void validate(Command command) {
        if (command == null || command.operation() == null) {
            throw new IllegalArgumentException("Invalid relay command");
        }
        validateUuid(command.reservationId());
        if (command.operation() == Operation.RESERVE) {
            if (command.recipientId() == null || !NodeIdentity.isCanonicalId(command.recipientId())
                    || command.kind() == null || command.bytes() <= 0
                    || command.bytes() > RelayStorage.MAX_QUOTA
                    || command.retentionMillis() <= 0
                    || command.retentionMillis() > RelayStorage.MAX_RETENTION_MILLIS
                    || command.index() != 0 || command.ciphertext() != null) {
                throw new IllegalArgumentException("Invalid reserve command");
            }
        } else {
            if (command.recipientId() != null || command.kind() != null
                    || command.bytes() != 0 || command.retentionMillis() != 0) {
                throw new IllegalArgumentException("Invalid relay command fields");
            }
            if (command.operation() == Operation.APPEND) {
                if (command.index() < 0 || command.index() >= RelayStorage.MAX_CHUNKS
                        || command.ciphertext() == null || command.ciphertext().length == 0
                        || command.ciphertext().length > RelayStorage.MAX_CHUNK_BYTES) {
                    throw new IllegalArgumentException("Invalid upload chunk");
                }
            } else if (command.index() != 0 || command.ciphertext() != null) {
                throw new IllegalArgumentException("Unexpected upload data");
            }
        }
    }

    private static void validateUuid(String value) {
        if (value == null || !CanonicalUuid.matchesParsed(value)) {
            throw new IllegalArgumentException("Invalid relay UUID");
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

    private static byte[] commandData(String source, String destination, String requestId,
            Command command) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SENCENTRA-RELAY-UPLOAD-V1");
            out.writeUTF(source);
            out.writeUTF(destination);
            out.writeUTF(requestId);
            out.writeUTF(command.operation().name());
            out.writeUTF(command.reservationId());
            out.writeUTF(command.recipientId() == null ? "" : command.recipientId());
            out.writeUTF(command.kind() == null ? "" : command.kind().name());
            out.writeLong(command.bytes());
            out.writeLong(command.retentionMillis());
            out.writeInt(command.index());
            byte[] chunk = command.ciphertext();
            out.writeInt(chunk == null ? 0 : chunk.length);
            if (chunk != null)
                out.write(chunk);
            out.writeLong(command.expiresAt());
        }
        return buffer.toByteArray();
    }

    private static byte[] resultData(String source, String destination, String requestId,
            Result result) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SENCENTRA-RELAY-UPLOAD-RESULT-V1");
            out.writeUTF(source);
            out.writeUTF(destination);
            out.writeUTF(requestId);
            out.writeUTF(result.operation().name());
            out.writeUTF(result.reservationId());
            out.writeBoolean(result.accepted());
            out.writeLong(result.uploadDeadline());
            out.writeLong(result.expiresAt());
        }
        return buffer.toByteArray();
    }
}
