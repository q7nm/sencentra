package io.github.q7nm.sencentra.network.relay;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.protocol.JsonDecoding;

import io.github.q7nm.sencentra.network.transport.PeerConnection;

import tools.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.files.offline.FileShardReceipt;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.security.offline.OfflineReceipt;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.PublicKey;
import java.security.Signature;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class RelayReceiptService {

    private static final long REQUEST_LIFETIME = 30_000;
    private static final long CLOCK_TOLERANCE = 5_000;
    private static final int MAX_PENDING = 32;

    public enum Operation {
        SUBMIT, LIST, FILE_SUBMIT, FILE_LIST
    }

    public record Request(Operation operation, String cursor, OfflineReceipt receipt,
            byte[] fileReceipt, long expiresAt, byte[] signature) {
    }

    public record Reply(Operation operation, boolean accepted, List<OfflineReceipt> receipts,
            List<byte[]> fileReceipts, byte[] signature) {
    }

    private record Pending(String peerId, Request request, CompletableFuture<Reply> future) {
    }

    private final NodeIdentity identity;
    private final PeerManager peers;
    private final ObjectMapper mapper;
    private final RelayStorage storage;
    private final ConcurrentHashMap<String, Pending> pending = new ConcurrentHashMap<>();

    public RelayReceiptService(NodeIdentity identity, PeerManager peers, ObjectMapper mapper,
            RelayStorage storage) {
        this.identity = Objects.requireNonNull(identity);
        this.peers = Objects.requireNonNull(peers);
        this.mapper = Objects.requireNonNull(mapper);
        this.storage = Objects.requireNonNull(storage);
    }

    public CompletableFuture<Boolean> submit(String relayId, String reservationId,
            String messageId, String senderId) {
        try {
            var receipt = OfflineReceipt.create(identity, relayId, reservationId, messageId, senderId);
            return request(relayId, Operation.SUBMIT, null, receipt, null)
                    .thenApply(nonnullValue -> Objects.requireNonNull(nonnullValue).accepted());
        } catch (Exception exception) {
            return CompletableFuture.failedFuture(exception);
        }
    }

    public CompletableFuture<List<OfflineReceipt>> list(String relayId, String cursor) {
        return request(relayId, Operation.LIST, cursor, null, null).thenApply(reply -> List.copyOf(reply.receipts()));
    }

    public CompletableFuture<Boolean> submitFile(String relayId, FileShardReceipt receipt) {
        try {
            receipt.verify();
            if (!relayId.equals(receipt.header().relayId())
                    || !identity.nodeId().equals(receipt.header().destinationId()))
                throw new SecurityException("File receipt context mismatch");
            return request(relayId, Operation.FILE_SUBMIT, null, null, receipt.encode())
                    .thenApply(nonnullValue -> Objects.requireNonNull(nonnullValue).accepted());
        } catch (Exception exception) {
            return CompletableFuture.failedFuture(exception);
        }
    }

    public CompletableFuture<List<FileShardReceipt>> listFiles(String relayId, String cursor) {
        return request(relayId, Operation.FILE_LIST, cursor, null, null).thenApply(reply -> {
            try {
                var result = new ArrayList<FileShardReceipt>();
                for (var bytes : reply.fileReceipts())
                    result.add(FileShardReceipt.decode(bytes));
                return List.copyOf(result);
            } catch (IOException exception) {
                throw new CompletionException(exception);
            }
        });
    }

    private CompletableFuture<Reply> request(String relayId, Operation operation,
            String cursor, OfflineReceipt receipt, byte[] fileReceipt) {
        var connection = peers.getConnection(relayId).orElse(null);
        if (connection == null || connection.isClosed()) {
            return CompletableFuture.failedFuture(new IOException("Relay is not connected"));
        }
        String id = UUID.randomUUID().toString();
        var result = new CompletableFuture<Reply>();
        var unsigned = new Request(operation, cursor, receipt, fileReceipt,
                System.currentTimeMillis() + REQUEST_LIFETIME, null);
        var entry = new Pending(relayId, unsigned, result);
        synchronized (pending) {
            if (pending.size() >= MAX_PENDING) {
                return CompletableFuture.failedFuture(new IOException("Too many pending receipt requests"));
            }
            pending.put(id, entry);
        }
        result.orTimeout(10, TimeUnit.SECONDS).whenComplete((value, error) -> pending.remove(id, entry));
        try {
            validate(unsigned);
            var signed = new Request(operation, cursor, receipt, fileReceipt, unsigned.expiresAt(),
                    sign(requestData(identity.nodeId(), relayId, id, unsigned)));
            connection.send(new Packet(PacketType.STORAGE_RECEIPT, identity.nodeId(), relayId,
                    id, 0, List.of(), 0, mapper.valueToTree(signed)));
        } catch (Exception exception) {
            result.completeExceptionally(exception);
        }
        return result;
    }

    public void handle(Packet packet, String peerId, PeerConnection connection, PublicKey peerKey)
            throws Exception {
        if (!peerId.equals(packet.sourceId()) || !identity.nodeId().equals(packet.destinationId())
                || packet.requestId() == null || !packet.path().isEmpty()
                || packet.ttl() != 0 || packet.hopIndex() != 0) {
            throw new SecurityException("Invalid relay receipt packet");
        }
        validateUuid(packet.requestId());
        if (packet.type() == PacketType.STORAGE_RECEIPT_RESULT) {
            var entry = pending.get(packet.requestId());
            if (entry == null || !entry.peerId().equals(peerId))
                return;
            var reply = JsonDecoding.tree(mapper, packet.payload(), Reply.class);
            validateReply(entry.request(), reply, peerId);
            if (!verify(peerKey, replyData(peerId, identity.nodeId(), packet.requestId(), reply),
                    reply.signature()))
                throw new SecurityException("Invalid receipt reply signature");
            entry.future().complete(reply);
            return;
        }
        if (packet.type() != PacketType.STORAGE_RECEIPT) {
            throw new IllegalArgumentException("Invalid receipt packet type");
        }
        var request = JsonDecoding.tree(mapper, packet.payload(), Request.class);
        validate(request);
        long now = System.currentTimeMillis();
        if (request.expiresAt() <= now || request.expiresAt() > now + REQUEST_LIFETIME + CLOCK_TOLERANCE
                || !verify(peerKey, requestData(peerId, identity.nodeId(), packet.requestId(), request),
                        request.signature()))
            throw new SecurityException("Invalid signed receipt request");

        boolean accepted = switch (request.operation()) {
            case LIST, FILE_LIST -> true;
            case SUBMIT -> storage.acceptReceipt(identity.nodeId(), peerId, request.receipt());
            case FILE_SUBMIT -> storage.acceptFileReceipt(identity.nodeId(), peerId,
                    FileShardReceipt.decode(request.fileReceipt()));
        };
        List<OfflineReceipt> receipts = request.operation() == Operation.LIST
                ? storage.listReceipts(peerId, request.cursor())
                : List.of();
        List<byte[]> fileReceipts = request.operation() == Operation.FILE_LIST
                ? storage.listFileReceipts(peerId, request.cursor()).stream()
                        .map(nonnullValue -> Objects.requireNonNull(nonnullValue).encode()).toList()
                : List.of();
        var unsigned = new Reply(request.operation(), accepted, receipts, fileReceipts, null);
        var reply = new Reply(unsigned.operation(), accepted, receipts, fileReceipts,
                sign(replyData(identity.nodeId(), peerId, packet.requestId(), unsigned)));
        connection.send(new Packet(PacketType.STORAGE_RECEIPT_RESULT, identity.nodeId(), peerId,
                packet.requestId(), 0, List.of(), 0, mapper.valueToTree(reply)));
    }

    private static void validate(Request request) {
        if (request == null || request.operation() == null) {
            throw new IllegalArgumentException("Invalid receipt request");
        }
        switch (request.operation()) {
            case LIST, FILE_LIST -> {
                if (request.cursor() != null)
                    validateUuid(request.cursor());
                if (request.receipt() != null || request.fileReceipt() != null)
                    throw new IllegalArgumentException("Unexpected receipt");
            }
            case SUBMIT -> {
                if (request.cursor() != null || request.receipt() == null || request.fileReceipt() != null)
                    throw new IllegalArgumentException("Invalid message receipt request");
            }
            case FILE_SUBMIT -> {
                if (request.cursor() != null || request.receipt() != null || request.fileReceipt() == null
                        || request.fileReceipt().length != FileShardReceipt.ENCODED_BYTES)
                    throw new IllegalArgumentException("Invalid file receipt request");
            }
        }
    }

    private void validateReply(Request request, Reply reply, String relayId) throws Exception {
        if (reply == null || reply.operation() != request.operation() || reply.receipts() == null
                || reply.receipts().size() > RelayStorage.DOWNLOAD_PAGE_SIZE
                || (reply.fileReceipts() != null && reply.fileReceipts().size() > RelayStorage.DOWNLOAD_PAGE_SIZE)) {
            throw new SecurityException("Unexpected receipt reply");
        }
        boolean hasFiles = reply.fileReceipts() != null && !reply.fileReceipts().isEmpty();
        if (request.operation() == Operation.SUBMIT || request.operation() == Operation.FILE_SUBMIT) {
            if (!reply.receipts().isEmpty() || hasFiles)
                throw new SecurityException("Unexpected receipt list");
            return;
        }
        if (!reply.accepted())
            throw new SecurityException("Receipt list refused");
        if (request.operation() == Operation.FILE_LIST) {
            if (!reply.receipts().isEmpty() || reply.fileReceipts() == null)
                throw new SecurityException("Invalid file receipt list");
            String previous = request.cursor() == null ? "" : request.cursor();
            for (var bytes : reply.fileReceipts()) {
                var receipt = FileShardReceipt.decode(bytes);
                receipt.verify();
                var header = receipt.header();
                if (!relayId.equals(header.relayId()) || !identity.nodeId().equals(header.sourceId())
                        || header.reservationId().compareTo(previous) <= 0)
                    throw new SecurityException("Invalid file receipt context");
                previous = header.reservationId();
            }
            return;
        }
        if (hasFiles)
            throw new SecurityException("Unexpected file receipts");
        String previous = request.cursor() == null ? "" : request.cursor();
        for (var receipt : reply.receipts()) {
            if (receipt == null || !relayId.equals(receipt.relayId())
                    || !identity.nodeId().equals(receipt.senderId())
                    || receipt.reservationId().compareTo(previous) <= 0) {
                throw new SecurityException("Invalid receipt list");
            }
            previous = receipt.reservationId();
        }
    }

    private static void validateUuid(String value) {
        if (value == null || !CanonicalUuid.matchesParsed(value)) {
            throw new IllegalArgumentException("Invalid receipt request UUID");
        }
    }

    private byte[] sign(byte[] data) throws Exception {
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(identity.keyPair().getPrivate());
        signer.update(data);
        return signer.sign();
    }

    private static boolean verify(PublicKey key, byte[] data, byte[] signed) throws Exception {
        if (signed == null || signed.length != 64)
            return false;
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(data);
        return verifier.verify(signed);
    }

    private static void header(DataOutputStream out, String domain, String source, String destination,
            String requestId, Operation operation) throws IOException {
        out.writeUTF(domain);
        out.writeUTF(source);
        out.writeUTF(destination);
        out.writeUTF(requestId);
        out.writeUTF(operation.name());
    }

    private static void writeReceipt(DataOutputStream out, OfflineReceipt receipt) throws IOException {
        byte[] data = receipt.signedData();
        out.writeInt(data.length);
        out.write(data);
        out.write(receipt.signature());
    }

    private static byte[] requestData(String source, String destination, String requestId,
            Request request) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            header(out, "SENCENTRA-RELAY-RECEIPT-REQUEST-V1", source, destination, requestId, request.operation());
            out.writeLong(request.expiresAt());
            out.writeUTF(request.cursor() == null ? "" : request.cursor());
            out.writeBoolean(request.receipt() != null);
            if (request.receipt() != null)
                writeReceipt(out, request.receipt());
            if (request.operation() == Operation.FILE_SUBMIT)
                out.write(request.fileReceipt());
        }
        return buffer.toByteArray();
    }

    private static byte[] replyData(String source, String destination, String requestId,
            Reply reply) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            header(out, "SENCENTRA-RELAY-RECEIPT-RESULT-V1", source, destination, requestId, reply.operation());
            out.writeBoolean(reply.accepted());
            out.writeInt(reply.receipts().size());
            for (var receipt : reply.receipts())
                writeReceipt(out, receipt);
            if (reply.operation() == Operation.FILE_LIST) {
                out.writeInt(reply.fileReceipts().size());
                for (var receipt : reply.fileReceipts())
                    out.write(receipt);
            }
        }
        return buffer.toByteArray();
    }
}
