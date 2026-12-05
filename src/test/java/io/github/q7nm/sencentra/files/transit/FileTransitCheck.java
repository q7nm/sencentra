package io.github.q7nm.sencentra.files.transit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.StreamFrameCodec;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.files.FileChunkPayload;
import io.github.q7nm.sencentra.protocol.payload.files.FileProofPayload;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

public final class FileTransitCheck {
        private static final ObjectMapper MAPPER = new ObjectMapper();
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
                int written = codec.write(out, first, size -> guard.admit(first, A, LIMIT, size));
                require(written == out.size() && written > FileManifest.CHUNK_BYTES, "wire accounting");
                require(guard.admit(codec.read(new ByteArrayInputStream(out.toByteArray())), A, LIMIT, written),
                                "wire JSON retry");
                int lastWire = codec.write(out, last, size -> guard.admit(last, A, LIMIT, size));
                var usage = guard.usage(A, A, B, id);
                require(usage.uniqueChunks() == 2
                                && usage.uniqueCiphertextBytes() == bytes + 2L * FileManifest.CHUNK_OVERHEAD
                                && usage.wireBytes() == 2L * written + lastWire, "unique chunks versus retries");

                int before = out.size();
                require(codec.write(out, last, size -> guard.admit(last, A, 0, size)) == 0 && out.size() == before,
                                "limit reduction does not write");
                require(!guard.admit(chunk(id, bytes + 1, 0, FileManifest.CHUNK_BYTES + FileManifest.CHUNK_OVERHEAD),
                                A, LIMIT, written), "size binding");
                require(guard.admit(first, S, LIMIT, written), "other authenticated ingress has independent tracking");
                require(!guard.admit(mutated(last, "fileBytes", "5"), A, LIMIT, lastWire), "string size");
                require(!guard.admit(mutated(last, "index", "1"), A, LIMIT, lastWire), "string index");
                require(!guard.admit(mutated(last, "ciphertext", "AAAA"), A, LIMIT, lastWire),
                                "wrong ciphertext length");
                require(!guard.admit(mutated(last, "transferId", "not-a-uuid"), A, LIMIT, lastWire),
                                "invalid transfer ID");
                var extra = ((ObjectNode) last.payload()).deepCopy().put("extra", "ignored?");
                require(!guard.admit(packet(PacketType.FILE_CHUNK, extra), A, LIMIT, lastWire), "extra field");
                require(!guard.admit(
                                packet(PacketType.FILE_CHUNK, ((ObjectNode) last.payload()).deepCopy().put("index", 2)),
                                A, LIMIT, lastWire), "index outside file");
                require(!guard.admit(
                                packet(PacketType.FILE_CHUNK,
                                                ((ObjectNode) last.payload()).deepCopy().put("fileBytes", 1.5)),
                                A, LIMIT, lastWire), "fractional size");

                Packet finish = proof(PacketType.FILE_FINISH, id, bytes, -1);
                require(!guard.admit(finish, A, 0, 512), "zero blocks finish");
                require(guard.admit(finish, A, LIMIT, 512), "finish");
                require(!guard.admit(proof(PacketType.FILE_FINISH, id, bytes, 0), A, LIMIT, 512), "finish index");
                require(guard.admit(proof(PacketType.FILE_ACK, id, bytes, 0), B, 0, 512),
                                "ACK independent of relay limit");
                require(guard.admit(proof(PacketType.FILE_FINISH, UUID.randomUUID().toString(), 0, -1), A, LIMIT, 512),
                                "empty finish");

                FileTransitGuard bounded = new FileTransitGuard(clock::get);
                for (int i = 0; i < FileTransitGuard.MAX_TRANSFERS_PER_PEER; i++) {
                        require(bounded.admit(proof(PacketType.FILE_FINISH, UUID.randomUUID().toString(), 0, -1),
                                        A, LIMIT, 512), "bounded insertion");
                }
                Packet next = proof(PacketType.FILE_FINISH, UUID.randomUUID().toString(), 0, -1);
                require(!bounded.admit(next, A, LIMIT, 512), "no active eviction");
                require(bounded.admit(next, S, LIMIT, 512), "independent peer capacity");
                clock.addAndGet(FileTransitGuard.IDLE_NANOS + 1);
                require(bounded.admit(next, A, LIMIT, 512), "idle expiry");

                FileTransitGuard rate = new FileTransitGuard();
                int attempts = 0;
                while (attempts < 64 && rate.admit(first, A, LIMIT, written))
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
