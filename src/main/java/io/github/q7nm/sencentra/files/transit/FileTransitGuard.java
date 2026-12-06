package io.github.q7nm.sencentra.files.transit;

import java.util.Base64;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.network.metrics.TokenBucket;
import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;

public final class FileTransitGuard {

    static final int MAX_TRANSFERS = 1024;
    static final int MAX_TRANSFERS_PER_PEER = 64;
    static final int MAX_PEERS = 1024;
    static final long IDLE_NANOS = TimeUnit.MINUTES.toNanos(10);
    private static final long MIB = 1024L * 1024;

    private record TransferKey(String sourceId, String destinationId, String transferId) {
    }

    private record Geometry(String transferId, long fileBytes, int index, int ciphertextBytes) {
    }

    record Usage(long uniqueCiphertextBytes, long wireBytes, int uniqueChunks) {
    }

    private static final class Transfer {

        final long fileBytes;
        final BitSet chunks = new BitSet();
        long lastSeen;
        long uniqueCiphertextBytes;
        long wireBytes;
        boolean finishSeen;

        Transfer(long fileBytes, long now) {
            this.fileBytes = fileBytes;
            lastSeen = now;
        }
    }

    private static final class PeerBudget {

        final TokenBucket wire;
        final TokenBucket retries = new TokenBucket(2 * MIB, MIB);
        final Map<TransferKey, Transfer> transfers = new HashMap<>();
        long lastSeen;

        PeerBudget(long now, long bytesPerSecond) {
            wire = new TokenBucket(8 * MIB, bytesPerSecond);
            lastSeen = now;
        }
    }

    private final Map<String, PeerBudget> peers = new HashMap<>();
    private long bytesPerSecond = NetworkLimits.DEFAULT_FILE_RELAY_BYTES_PER_SECOND;
    private final TokenBucket wire = new TokenBucket(16 * MIB, 2 * bytesPerSecond);
    private final TokenBucket retries = new TokenBucket(4 * MIB, 2 * MIB);
    private final LongSupplier clock;
    private long lastSweep;
    private int transferCount;

    public FileTransitGuard() {
        this(System::nanoTime);
    }

    FileTransitGuard(LongSupplier clock) {
        this.clock = Objects.requireNonNull(clock);
        lastSweep = clock.getAsLong();
    }

    public synchronized long getBytesPerSecond() {
        return bytesPerSecond;
    }

    public synchronized void setBytesPerSecond(long next) {
        NetworkLimits.validateFileRelayRate(next);
        if (next == bytesPerSecond)
            return;
        wire.setRefillPerSecond(2 * next);
        for (PeerBudget peer : peers.values())
            peer.wire.setRefillPerSecond(next);
        bytesPerSecond = next;
    }

    public static boolean handles(PacketType type) {
        return type == PacketType.FILE_CHUNK || type == PacketType.FILE_FINISH || type == PacketType.FILE_ACK;
    }

    public static boolean validFileAttempt(Packet packet) {
        return (packet.type() == PacketType.FILE_CHUNK || packet.type() == PacketType.FILE_FINISH)
                && geometry(packet) != null;
    }

    public enum Decision {

        ALLOW, INVALID, POLICY, CAPACITY, RATE
    }

    public boolean admit(Packet packet, String authenticatedPeerId, long maxFileBytes, int wireBytes) {
        return decide(packet, authenticatedPeerId, maxFileBytes, wireBytes) == Decision.ALLOW;
    }

    public synchronized Decision decide(Packet packet, String authenticatedPeerId, long maxFileBytes, int wireBytes) {
        if (packet == null || !handles(packet.type()) || authenticatedPeerId == null
                || !NodeIdentity.isCanonicalId(authenticatedPeerId)
                || packet.destinationId() == null || wireBytes <= 0
                || wireBytes > NetworkLimits.MAX_FRAME_BYTES + 4)
            return Decision.INVALID;

        Geometry geometry = geometry(packet);
        if (geometry == null)
            return Decision.INVALID;
        boolean ack = packet.type() == PacketType.FILE_ACK;
        if (!ack && Math.max(1, geometry.fileBytes()) > maxFileBytes)
            return Decision.POLICY;

        long now = clock.getAsLong();
        sweep(now);
        PeerBudget peer = peers.get(authenticatedPeerId);
        if (peer == null) {
            if (peers.size() >= MAX_PEERS)
                return Decision.CAPACITY;
            peer = new PeerBudget(now, bytesPerSecond);
            peers.put(authenticatedPeerId, peer);
        }
        peer.lastSeen = now;

        TransferKey key = new TransferKey(packet.sourceId(), packet.destinationId(), geometry.transferId());
        Transfer transfer = ack ? null : peer.transfers.get(key);
        if (!ack && transfer == null && (transferCount >= MAX_TRANSFERS
                || peer.transfers.size() >= MAX_TRANSFERS_PER_PEER))
            return Decision.CAPACITY;
        if (transfer != null && transfer.fileBytes != geometry.fileBytes())
            return Decision.INVALID;
        boolean repeated = transfer != null && (geometry.index() < 0
                ? transfer.finishSeen
                : transfer.chunks.get(geometry.index()));

        if (!peer.wire.tryConsume(wireBytes) || !wire.tryConsume(wireBytes))
            return Decision.RATE;
        if (repeated && (!peer.retries.tryConsume(wireBytes) || !retries.tryConsume(wireBytes)))
            return Decision.RATE;
        if (ack)
            return Decision.ALLOW;

        if (transfer == null) {
            transfer = new Transfer(geometry.fileBytes(), now);
            peer.transfers.put(key, transfer);
            transferCount++;
        }
        transfer.lastSeen = now;
        transfer.wireBytes += wireBytes;
        if (geometry.index() < 0) {
            transfer.finishSeen = true;
        } else if (!repeated) {
            transfer.chunks.set(geometry.index());
            transfer.uniqueCiphertextBytes += geometry.ciphertextBytes();
        }
        return Decision.ALLOW;
    }

    private void sweep(long now) {
        if (now - lastSweep < TimeUnit.SECONDS.toNanos(1))
            return;
        lastSweep = now;
        var iterator = peers.values().iterator();
        while (iterator.hasNext()) {
            PeerBudget peer = iterator.next();
            int before = peer.transfers.size();
            peer.transfers.values().removeIf(t -> now - t.lastSeen >= IDLE_NANOS);
            transferCount -= before - peer.transfers.size();
            if (peer.transfers.isEmpty() && now - peer.lastSeen >= IDLE_NANOS)
                iterator.remove();
        }
    }

    synchronized Usage usage(String peerId, String sourceId, String destinationId, String transferId) {
        PeerBudget peer = peers.get(peerId);
        if (peer == null)
            return null;
        Transfer transfer = peer.transfers.get(new TransferKey(sourceId, destinationId, transferId));
        return transfer == null ? null
                : new Usage(transfer.uniqueCiphertextBytes,
                        transfer.wireBytes, transfer.chunks.cardinality());
    }

    private static Geometry geometry(Packet packet) {
        JsonNode payload = packet.payload();
        if (payload == null || !payload.isObject() || payload.size() != 4
                || !payload.path("transferId").isString()
                || !payload.path("fileBytes").isIntegralNumber() || !payload.path("fileBytes").canConvertToLong()
                || !payload.path("index").isIntegralNumber() || !payload.path("index").canConvertToInt())
            return null;

        String id = payload.path("transferId").stringValue();
        long bytes = payload.path("fileBytes").longValue();
        int index = payload.path("index").intValue();
        try {
            if (id.length() != 36 || !CanonicalUuid.matchesParsed(id)
                    || bytes < 0 || bytes > FileManifest.MAX_FILE_BYTES)
                return null;
            if (packet.type() == PacketType.FILE_CHUNK) {
                long offset = (long) index * FileManifest.CHUNK_BYTES;
                if (index < 0 || offset >= bytes)
                    return null;
                int expected = (int) Math.min(FileManifest.CHUNK_BYTES, bytes - offset) + FileManifest.CHUNK_OVERHEAD;
                byte[] ciphertext = decode(payload.path("ciphertext"), expected);
                if (ciphertext == null)
                    return null;
                return new Geometry(id, bytes, index, ciphertext.length);
            }
            if (index < -1 || index >= (bytes + FileManifest.CHUNK_BYTES - 1) / FileManifest.CHUNK_BYTES
                    || (packet.type() == PacketType.FILE_FINISH && index != -1)
                    || decode(payload.path("proof"), 32) == null)
                return null;
            return new Geometry(id, bytes, index, 0);
        } catch (IllegalArgumentException | JacksonException exception) {
            return null;
        }
    }

    private static byte[] decode(JsonNode value, int expected) {
        byte[] decoded;
        if (value.isBinary()) {
            decoded = value.binaryValue();
        } else if (value.isString()) {
            String encoded = value.stringValue();
            if (encoded.length() != 4 * ((expected + 2) / 3))
                return null;
            decoded = Base64.getDecoder().decode(encoded);
        } else {
            return null;
        }
        return decoded != null && decoded.length == expected ? decoded : null;
    }
}
