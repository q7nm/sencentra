package io.github.q7nm.sencentra;

import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;

import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.crypto.FileProof;
import io.github.q7nm.sencentra.files.storage.FileProgressStorage;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.protocol.payload.files.FileChunkPayload;
import io.github.q7nm.sencentra.protocol.payload.files.FileProofPayload;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

public final class FileLiveCheck {

    public static void main(String[] args) throws Exception {
        String a = "a".repeat(64), b = "b".repeat(64), c = "c".repeat(64);
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        var manifest = new FileManifest(id, a, b, now, "test.bin", "application/octet-stream",
                FileManifest.CHUNK_BYTES + 1, "1".repeat(64));
        byte[] key = FileChunkCipher.generateKey();
        try (var cipher = new FileChunkCipher(manifest, key)) {
            var chunk = new FileChunkPayload(id, manifest.size(), 1, cipher.encrypt(1, new byte[] { 7 }));
            check(chunk.ciphertext().length == 30, "tail size");
            byte[] proof = FileProof.create(manifest, key, true, 1);
            var ack = new FileProofPayload(id, manifest.size(), 1, proof);
            check(FileProof.verify(manifest, key, true, 1, ack.proof()), "valid proof");
            check(!FileProof.verify(manifest, key, true, 0, proof), "wrong index accepted");
            check(!FileProof.verify(manifest, key, true, -1, FileProof.create(manifest, key, false, -1)),
                    "finish reflected as acknowledgement");
            proof[0] ^= 1;
            check(!FileProof.verify(manifest, key, true, 1, proof), "forged proof accepted");
        } finally {
            Arrays.fill(key, (byte) 0);
        }
        var dir = Files.createTempDirectory("sencentra-file-live-check-");
        try {
            var db = new DatabaseManager(dir.resolve("test.db"));
            db.initialize();
            var messages = new MessageStorage(db);
            var progress = new FileProgressStorage(db);
            messages.recordFileOffer(new Message(id, a, b, new byte[0], new byte[] { 1 }, now, "QUEUED", false, true),
                    now, null);
            check(progress.nextOutgoing(a, now).isEmpty(), "pending file eligible");
            messages.recordFileDecision(new Message(UUID.randomUUID().toString(), b, a, new byte[] { 1 },
                    new byte[] { 2 }, now, "RECEIVED", false, true), id, true);
            var row = progress.nextOutgoing(a, now).orElseThrow();
            check(progress.reserveAttempt(row, now, now + 1000), "attempt not reserved");
            check(progress.nextOutgoing(a, now).isEmpty(), "duplicate concurrent attempt");
            check(!progress.retryRejected(row, now + 999, now + 100), "stale refusal reservation");
            check(progress.retryRejected(row, now + 1000, now + 100), "verified refusal reschedules");
            check(!progress.retryRejected(row, now + 1000, now + 100), "duplicate refusal reservation");
            check(progress.nextOutgoing(a, now + 100).orElseThrow().nextChunk() == 0,
                    "refusal leaves progress unchanged");
            check(progress.reserveAttempt(row, now + 100, now + 2000), "retry reservation");
            check(!progress.acknowledge(id, a, c, 0, 2), "foreign ack");
            check(!progress.acknowledge(id, a, b, 1, 2), "out-of-order ack");
            check(!progress.acknowledge(id, a, b, -1, 2), "premature final ack");
            check(progress.acknowledge(id, a, b, 0, 2), "first ack");
            check(!progress.retryRejected(row, now + 2000, now + 200), "refusal cannot undo ACK");
            check(!progress.acknowledge(id, a, b, 0, 2), "duplicate counted");
            check(new FileProgressStorage(db).find(id).orElseThrow().nextChunk() == 1, "restart progress");
            check(progress.acknowledge(id, a, b, 1, 2), "second ack");
            check(!progress.find(id).orElseThrow().delivered(), "premature delivery");
            check(progress.acknowledge(id, a, b, -1, 2), "final ack");
            check(progress.find(id).orElseThrow().delivered(), "delivery not persisted");
            check(progress.nextOutgoing(a, now + 2000).isEmpty(), "delivered file scheduled");

            String direct = UUID.randomUUID().toString();
            messages.recordFileOffer(
                    new Message(direct, a, b, new byte[0], new byte[] { 1 }, now, "QUEUED", false, true), now, null);
            messages.recordFileDecision(new Message(UUID.randomUUID().toString(), b, a, new byte[] { 1 },
                    new byte[] { 2 }, now, "RECEIVED", false, true), direct, true);
            var directRow = progress.nextOutgoing(a, now).orElseThrow();
            check(progress.reserveAttempt(directRow, now, now + 30_000), "direct window reserved");
            check(progress.windowChunkState(directRow, now + 30_000, 2) == FileProgressStorage.WindowChunkState.PENDING,
                    "reserved window chunk eligible");
            check(progress.windowChunkState(directRow, now + 30_000,
                    4) == FileProgressStorage.WindowChunkState.INACTIVE, "future window not eligible");
            check(progress.windowChunkState(directRow, now + 29_000,
                    0) == FileProgressStorage.WindowChunkState.INACTIVE, "stale reservation not eligible");
            check(!progress.acknowledgeDirect(direct, a, c, 1, 6), "foreign window ACK");
            check(!progress.acknowledgeDirect(direct, a, b, 4, 6), "outside window ACK");
            check(progress.acknowledgeRelayed(direct, a, b, 2, 6), "out-of-order relayed window ACK");
            check(progress.windowChunkState(directRow, now + 30_000,
                    2) == FileProgressStorage.WindowChunkState.CONFIRMED, "durable later confirmation");
            check(!progress.acknowledgeDirect(direct, a, b, 2, 6), "duplicate window ACK");
            check(progress.find(direct).orElseThrow().nextChunk() == 0, "gap skipped");
            check(progress.acknowledgeDirect(direct, a, b, 0, 6), "window prefix");
            check(progress.nextOutgoing(a, now).isEmpty(), "partial window released early");
            var partial = progress.find(direct).orElseThrow();
            check(progress.retryRejected(partial, now + 30_000, now + 100), "partial window retry");
            check(progress.windowChunkState(directRow, now + 30_000,
                    3) == FileProgressStorage.WindowChunkState.INACTIVE, "rejected reservation invalidated");
            check(progress.reserveAttempt(partial, now + 100, now + 31_000), "partial window re-reserved");
            check(progress.windowChunkState(partial, now + 31_000, 2) == FileProgressStorage.WindowChunkState.CONFIRMED,
                    "retry skips durable later ACK");
            check(progress.windowChunkState(partial, now + 31_000, 1) == FileProgressStorage.WindowChunkState.PENDING,
                    "retry resumes missing chunk");
            check(new FileProgressStorage(db).acknowledgeDirect(direct, a, b, 1, 6), "durable gap fill");
            check(progress.find(direct).orElseThrow().nextChunk() == 3, "confirmed gap not restored");
            check(progress.acknowledgeRelayed(direct, a, b, 3, 6), "relayed window complete");
            check(progress.nextOutgoing(a, now).orElseThrow().nextChunk() == 4, "next window not ready");
            check(!progress.acknowledgeDirect(direct, a, b, -1, 6), "premature window completion");
            check(progress.acknowledgeRelayed(direct, a, b, 5, 6), "tail out of order");
            check(progress.acknowledgeDirect(direct, a, b, 4, 6), "tail gap");
            check(progress.acknowledgeRelayed(direct, a, b, -1, 6), "window finish");
            check(progress.find(direct).orElseThrow().delivered(), "window delivery missing");
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var p : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(p);
            }
        }
        System.out.println("Sencentra file proof and durable progress checks passed");
    }

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }
}
