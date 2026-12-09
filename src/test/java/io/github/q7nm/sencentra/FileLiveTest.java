package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.crypto.FileProof;
import io.github.q7nm.sencentra.files.storage.FileProgressStorage;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.protocol.payload.files.FileChunkPayload;
import io.github.q7nm.sencentra.protocol.payload.files.FileProofPayload;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

@Tag("component")
@Tag("file-live")
@Timeout(180)
final class FileLiveTest {

    @Test
    void authenticatesProofAndPersistsProgress(@TempDir Path dir) throws Exception {
        String a = "a".repeat(64), b = "b".repeat(64), c = "c".repeat(64);
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        var manifest = new FileManifest(id, a, b, now, "test.bin", "application/octet-stream",
                FileManifest.CHUNK_BYTES + 1, "1".repeat(64));
        byte[] key = FileChunkCipher.generateKey();
        try (var cipher = new FileChunkCipher(manifest, key)) {
            var chunk = new FileChunkPayload(id, manifest.size(), 1, cipher.encrypt(1, new byte[] { 7 }));
            assertTrue(chunk.ciphertext().length == 30, "tail size");
            byte[] proof = FileProof.create(manifest, key, true, 1);
            var ack = new FileProofPayload(id, manifest.size(), 1, proof);
            assertTrue(FileProof.verify(manifest, key, true, 1, ack.proof()), "valid proof");
            assertTrue(!FileProof.verify(manifest, key, true, 0, proof), "wrong index accepted");
            assertTrue(!FileProof.verify(manifest, key, true, -1, FileProof.create(manifest, key, false, -1)),
                    "finish reflected as acknowledgement");
            proof[0] ^= 1;
            assertTrue(!FileProof.verify(manifest, key, true, 1, proof), "forged proof accepted");
        } finally {
            Arrays.fill(key, (byte) 0);
        }
        try {
            var db = new DatabaseManager(dir.resolve("test.db"));
            db.initialize();
            var messages = new MessageStorage(db);
            var progress = new FileProgressStorage(db);
            messages.recordFileOffer(new Message(id, a, b, new byte[0], new byte[] { 1 }, now, "QUEUED", false, true),
                    now, null);
            assertTrue(progress.nextOutgoing(a, now).isEmpty(), "pending file eligible");
            messages.recordFileDecision(new Message(UUID.randomUUID().toString(), b, a, new byte[] { 1 },
                    new byte[] { 2 }, now, "RECEIVED", false, true), id, true);
            var row = progress.nextOutgoing(a, now).orElseThrow();
            assertTrue(progress.reserveAttempt(row, now, now + 1000), "attempt not reserved");
            assertTrue(progress.nextOutgoing(a, now).isEmpty(), "duplicate concurrent attempt");
            assertTrue(!progress.retryRejected(row, now + 999, now + 100), "stale refusal reservation");
            assertTrue(progress.retryRejected(row, now + 1000, now + 100), "verified refusal reschedules");
            assertTrue(!progress.retryRejected(row, now + 1000, now + 100), "duplicate refusal reservation");
            assertTrue(progress.nextOutgoing(a, now + 100).orElseThrow().nextChunk() == 0,
                    "refusal leaves progress unchanged");
            assertTrue(progress.reserveAttempt(row, now + 100, now + 2000), "retry reservation");
            assertTrue(!progress.acknowledge(id, a, c, 0, 2), "foreign ack");
            assertTrue(!progress.acknowledge(id, a, b, 1, 2), "out-of-order ack");
            assertTrue(!progress.acknowledge(id, a, b, -1, 2), "premature final ack");
            assertTrue(progress.acknowledge(id, a, b, 0, 2), "first ack");
            assertTrue(!progress.retryRejected(row, now + 2000, now + 200), "refusal cannot undo ACK");
            assertTrue(!progress.acknowledge(id, a, b, 0, 2), "duplicate counted");
            assertTrue(new FileProgressStorage(db).find(id).orElseThrow().nextChunk() == 1, "restart progress");
            assertTrue(progress.acknowledge(id, a, b, 1, 2), "second ack");
            assertTrue(!progress.find(id).orElseThrow().delivered(), "premature delivery");
            assertTrue(progress.acknowledge(id, a, b, -1, 2), "final ack");
            assertTrue(progress.find(id).orElseThrow().delivered(), "delivery not persisted");
            assertTrue(progress.nextOutgoing(a, now + 2000).isEmpty(), "delivered file scheduled");

            String direct = UUID.randomUUID().toString();
            messages.recordFileOffer(
                    new Message(direct, a, b, new byte[0], new byte[] { 1 }, now, "QUEUED", false, true), now, null);
            messages.recordFileDecision(new Message(UUID.randomUUID().toString(), b, a, new byte[] { 1 },
                    new byte[] { 2 }, now, "RECEIVED", false, true), direct, true);
            var directRow = progress.nextOutgoing(a, now).orElseThrow();
            assertTrue(progress.reserveAttempt(directRow, now, now + 30_000), "direct window reserved");
            assertTrue(progress.windowChunkState(directRow, now + 30_000,
                    2) == FileProgressStorage.WindowChunkState.PENDING, "reserved window chunk eligible");
            assertTrue(progress.windowChunkState(directRow, now + 30_000,
                    4) == FileProgressStorage.WindowChunkState.INACTIVE, "future window not eligible");
            assertTrue(progress.windowChunkState(directRow, now + 29_000,
                    0) == FileProgressStorage.WindowChunkState.INACTIVE, "stale reservation not eligible");
            assertTrue(!progress.acknowledgeDirect(direct, a, c, 1, 6), "foreign window ACK");
            assertTrue(!progress.acknowledgeDirect(direct, a, b, 4, 6), "outside window ACK");
            assertTrue(progress.acknowledgeRelayed(direct, a, b, 2, 6), "out-of-order relayed window ACK");
            assertTrue(progress.windowChunkState(directRow, now + 30_000,
                    2) == FileProgressStorage.WindowChunkState.CONFIRMED, "durable later confirmation");
            assertTrue(!progress.acknowledgeDirect(direct, a, b, 2, 6), "duplicate window ACK");
            assertTrue(progress.find(direct).orElseThrow().nextChunk() == 0, "gap skipped");
            assertTrue(progress.acknowledgeDirect(direct, a, b, 0, 6), "window prefix");
            assertTrue(progress.nextOutgoing(a, now).isEmpty(), "partial window released early");
            var partial = progress.find(direct).orElseThrow();
            assertTrue(progress.retryRejected(partial, now + 30_000, now + 100), "partial window retry");
            assertTrue(progress.windowChunkState(directRow, now + 30_000,
                    3) == FileProgressStorage.WindowChunkState.INACTIVE, "rejected reservation invalidated");
            assertTrue(progress.reserveAttempt(partial, now + 100, now + 31_000), "partial window re-reserved");
            assertTrue(progress.windowChunkState(partial, now + 31_000,
                    2) == FileProgressStorage.WindowChunkState.CONFIRMED, "retry skips durable later ACK");
            assertTrue(
                    progress.windowChunkState(partial, now + 31_000, 1) == FileProgressStorage.WindowChunkState.PENDING,
                    "retry resumes missing chunk");
            assertTrue(new FileProgressStorage(db).acknowledgeDirect(direct, a, b, 1, 6), "durable gap fill");
            assertTrue(progress.find(direct).orElseThrow().nextChunk() == 3, "confirmed gap not restored");
            assertTrue(progress.acknowledgeRelayed(direct, a, b, 3, 6), "relayed window complete");
            assertTrue(progress.nextOutgoing(a, now).orElseThrow().nextChunk() == 4, "next window not ready");
            assertTrue(!progress.acknowledgeDirect(direct, a, b, -1, 6), "premature window completion");
            assertTrue(progress.acknowledgeRelayed(direct, a, b, 5, 6), "tail out of order");
            assertTrue(progress.acknowledgeDirect(direct, a, b, 4, 6), "tail gap");
            assertTrue(progress.acknowledgeRelayed(direct, a, b, -1, 6), "window finish");
            assertTrue(progress.find(direct).orElseThrow().delivered(), "window delivery missing");
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var p : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(p);
            }
        }
    }
}
