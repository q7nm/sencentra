package io.github.q7nm.sencentra.files.transit;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.StreamFrameCodec;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.files.FileChunkPayload;
import io.github.q7nm.sencentra.protocol.payload.files.FileProofPayload;

public final class FileTransitCheck {

    private static final ObjectMapper MAPPER = JsonDecoding.createMapper();
    private static final String A = "a".repeat(64), B = "b".repeat(64), R = "c".repeat(64), S = "d".repeat(64);
    private static final long LIMIT = 100L * 1024 * 1024;

    public static void main(String[] args) throws Exception {
        AtomicLong clock = new AtomicLong();
        FileTransitGuard guard = new FileTransitGuard(clock::get);
        StreamFrameCodec codec = new StreamFrameCodec(new NetworkStatistics());
        String id = UUID.randomUUID().toString();
        long bytes = FileManifest.CHUNK_BYTES + 5;
        Packet first = chunk(id, bytes, 0, FileManifest.CHUNK_BYTES + FileManifest.CHUNK_OVERHEAD);
        Packet last = chunk(id, bytes, 1, 5 + FileManifest.CHUNK_OVERHEAD);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int written = codec.write(out, first,
                size -> guard.decide(first, A, LIMIT, size) == FileTransitGuard.Decision.ALLOW);
        require(written == out.size() && written > FileManifest.CHUNK_BYTES, "wire accounting");
        require(guard.decide(codec.read(new ByteArrayInputStream(out.toByteArray())), A, LIMIT,
                written) == FileTransitGuard.Decision.ALLOW, "wire JSON retry");
        int lastWire = codec.write(out, last,
                size -> guard.decide(last, A, LIMIT, size) == FileTransitGuard.Decision.ALLOW);
        var usage = guard.usage(A, A, B, id);
        require(usage.uniqueChunks() == 2 && usage.uniqueCiphertextBytes() == bytes + 2L * FileManifest.CHUNK_OVERHEAD
                && usage.wireBytes() == 2L * written + lastWire, "unique chunks versus retries");

        int before = out.size();
        require(codec.write(out, last, size -> guard.decide(last, A, 0, size) == FileTransitGuard.Decision.ALLOW) == 0
                && out.size() == before, "limit reduction does not write");
        require(guard.decide(chunk(id, bytes + 1, 0, FileManifest.CHUNK_BYTES + FileManifest.CHUNK_OVERHEAD), A, LIMIT,
                written) != FileTransitGuard.Decision.ALLOW, "size binding");
        require(guard.decide(first, S, LIMIT, written) == FileTransitGuard.Decision.ALLOW,
                "other authenticated ingress has independent tracking");
        require(guard.decide(mutated(last, "fileBytes", "5"), A, LIMIT, lastWire) != FileTransitGuard.Decision.ALLOW,
                "string size");
        require(guard.decide(mutated(last, "index", "1"), A, LIMIT, lastWire) != FileTransitGuard.Decision.ALLOW,
                "string index");
        require(guard.decide(mutated(last, "ciphertext", "AAAA"), A, LIMIT,
                lastWire) != FileTransitGuard.Decision.ALLOW, "wrong ciphertext length");
        require(guard.decide(mutated(last, "transferId", "not-a-uuid"), A, LIMIT,
                lastWire) != FileTransitGuard.Decision.ALLOW, "invalid transfer ID");
        var extra = ((ObjectNode) last.payload()).deepCopy().put("extra", "ignored?");
        require(guard.decide(packet(PacketType.FILE_CHUNK, extra), A, LIMIT,
                lastWire) != FileTransitGuard.Decision.ALLOW, "extra field");
        require(guard.decide(packet(PacketType.FILE_CHUNK, ((ObjectNode) last.payload()).deepCopy().put("index", 2)), A,
                LIMIT, lastWire) != FileTransitGuard.Decision.ALLOW, "index outside file");
        require(guard.decide(
                packet(PacketType.FILE_CHUNK, ((ObjectNode) last.payload()).deepCopy().put("fileBytes", 1.5)), A, LIMIT,
                lastWire) != FileTransitGuard.Decision.ALLOW, "fractional size");

        Packet finish = proof(PacketType.FILE_FINISH, id, bytes, -1);
        require(guard.decide(finish, A, 0, 512) != FileTransitGuard.Decision.ALLOW, "zero blocks finish");
        require(guard.decide(finish, A, LIMIT, 512) == FileTransitGuard.Decision.ALLOW, "finish");
        require(guard.decide(proof(PacketType.FILE_FINISH, id, bytes, 0), A, LIMIT,
                512) != FileTransitGuard.Decision.ALLOW, "finish index");
        require(guard.decide(proof(PacketType.FILE_ACK, id, bytes, 0), B, 0, 512) == FileTransitGuard.Decision.ALLOW,
                "ACK independent of relay limit");
        require(guard.decide(proof(PacketType.FILE_FINISH, UUID.randomUUID().toString(), 0, -1), A, LIMIT,
                512) == FileTransitGuard.Decision.ALLOW, "empty finish");

        FileTransitGuard bounded = new FileTransitGuard(clock::get);
        for (int i = 0; i < FileTransitGuard.MAX_TRANSFERS_PER_PEER; i++) {
            require(bounded.decide(proof(PacketType.FILE_FINISH, UUID.randomUUID().toString(), 0, -1), A, LIMIT,
                    512) == FileTransitGuard.Decision.ALLOW, "bounded insertion");
        }
        Packet next = proof(PacketType.FILE_FINISH, UUID.randomUUID().toString(), 0, -1);
        require(bounded.decide(next, A, LIMIT, 512) != FileTransitGuard.Decision.ALLOW, "no active eviction");
        require(bounded.decide(next, S, LIMIT, 512) == FileTransitGuard.Decision.ALLOW, "independent peer capacity");
        clock.addAndGet(FileTransitGuard.IDLE_NANOS + 1);
        require(bounded.decide(next, A, LIMIT, 512) == FileTransitGuard.Decision.ALLOW, "idle expiry");

        FileTransitGuard rate = new FileTransitGuard();
        int attempts = 0;
        while (attempts < 64 && rate.decide(first, A, LIMIT, written) == FileTransitGuard.Decision.ALLOW)
            attempts++;
        require(attempts > 1 && attempts < 64, "repeated wire budget");
        require(rate.usage(A, A, B, id).uniqueChunks() == 1, "retry never adds unique chunks");
        require(rate.getBytesPerSecond() == 4L * 1024 * 1024, "default rate unchanged");
        var beforeRateChange = rate.usage(A, A, B, id);
        rate.setBytesPerSecond(8L * 1024 * 1024);
        require(rate.getBytesPerSecond() == 8L * 1024 * 1024, "configured forwarding rate");
        require(rate.usage(A, A, B, id).equals(beforeRateChange), "rate change preserves transfer accounting");
        try {
            rate.setBytesPerSecond(0);
            throw new AssertionError("Invalid rate accepted");
        } catch (IllegalArgumentException expected) {
            require(rate.getBytesPerSecond() == 8L * 1024 * 1024, "invalid rate leaves policy intact");
        }
        System.out.println("Sencentra bounded file transit and wire accounting checks passed");
    }

    private static Packet chunk(String id, long bytes, int index, int length) {
        return packet(PacketType.FILE_CHUNK,
                MAPPER.valueToTree(new FileChunkPayload(id, bytes, index, new byte[length])));
    }

    private static Packet proof(PacketType type, String id, long bytes, int index) {
        return packet(type, MAPPER.valueToTree(new FileProofPayload(id, bytes, index, new byte[32])));
    }

    private static Packet mutated(Packet original, String field, String value) {
        return packet(original.type(), ((ObjectNode) original.payload()).deepCopy().put(field, value));
    }

    private static Packet packet(PacketType type, JsonNode payload) {
        return new Packet(type, A, B, UUID.randomUUID().toString(), 2, List.of(A, R, B), 1, payload);
    }

    private static void require(boolean condition, String reason) {
        if (!condition)
            throw new AssertionError(reason);
    }
}
