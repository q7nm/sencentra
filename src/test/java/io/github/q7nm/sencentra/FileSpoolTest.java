package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.crypto.FileProof;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.storage.FileStoragePolicy;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

@Tag("component")
@Tag("file-spool")
@Timeout(180)
final class FileSpoolTest {

    @Test
    void doesNotReverifyAnIncomingFileWithAnInvalidHash(@TempDir Path directory) throws Exception {
        var db = new DatabaseManager(directory.resolve("receiver.db"));
        db.initialize();
        byte[] key = FileChunkCipher.generateKey();
        String recipient = "b".repeat(64);
        byte[] contents = new byte[FileManifest.CHUNK_BYTES + 31];
        var manifest = new FileManifest(UUID.randomUUID().toString(), "a".repeat(64), recipient,
                System.currentTimeMillis(), "invalid.bin", "application/octet-stream", contents.length,
                "0".repeat(64));
        String id = manifest.transferId();
        try (var spool = new FileSpool(db, recipient, new byte[32]); var cipher = new FileChunkCipher(manifest, key)) {
            spool.acceptIncoming(manifest, key);
            FileSpoolFixtures.recordAcceptance(db, manifest);
            assertTrue(spool.appendIncoming(id, 0,
                    cipher.encrypt(0, Arrays.copyOfRange(contents, 0, FileManifest.CHUNK_BYTES))));
            assertTrue(spool.appendIncoming(id, 1,
                    cipher.encrypt(1, Arrays.copyOfRange(contents, FileManifest.CHUNK_BYTES, contents.length))));
            assertThrows(GeneralSecurityException.class, () -> spool.complete(id));
            for (int attempt = 0; attempt < 3; attempt++)
                assertFalse(spool.complete(id));
            assertEquals(FileSpool.State.RECEIVING, spool.snapshot(id).orElseThrow().state());
            assertEquals(2, spool.receivedChunks(id).cardinality());
        }
    }

    @Test
    void retriesCompletionAfterTheMissingChunkArrives(@TempDir Path directory) throws Exception {
        var db = new DatabaseManager(directory.resolve("receiver.db"));
        db.initialize();
        byte[] key = FileChunkCipher.generateKey();
        byte[] contents = { 1, 2, 3 };
        String recipient = "b".repeat(64);
        var manifest = new FileManifest(UUID.randomUUID().toString(), "a".repeat(64), recipient,
                System.currentTimeMillis(), "complete.bin", "application/octet-stream", contents.length,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(contents)));
        try (var spool = new FileSpool(db, recipient, new byte[32]); var cipher = new FileChunkCipher(manifest, key)) {
            String id = manifest.transferId();
            spool.acceptIncoming(manifest, key);
            FileSpoolFixtures.recordAcceptance(db, manifest);
            assertThrows(IOException.class, () -> spool.complete(id));
            assertTrue(spool.appendIncoming(id, 0, cipher.encrypt(0, contents)));
            assertTrue(spool.complete(id));
            assertEquals(FileSpool.State.COMPLETE, spool.snapshot(id).orElseThrow().state());
        }
    }

    @Test
    void encryptsResumesExportsAndCleansFiles(@TempDir Path directory) throws Exception {
        try {
            String a = "a".repeat(64);
            String b = "b".repeat(64);
            var senderDb = new DatabaseManager(directory.resolve("sender.db"));
            var receiverDb = new DatabaseManager(directory.resolve("receiver.db"));
            senderDb.initialize();
            receiverDb.initialize();
            Path source = directory.resolve("example.bin");
            byte[] original = new byte[FileManifest.CHUNK_BYTES + 31];
            new SecureRandom().nextBytes(original);
            Files.write(source, original);
            char[] password = "test-spool-password".toCharArray();
            try (var senderVault = new VaultManager(directory.resolve("sender.vault"));
                    var receiverVault = new VaultManager(directory.resolve("receiver.vault"))) {
                senderVault.create(password.clone());
                receiverVault.create(password.clone());
                FileManifest manifest;
                byte[] fileKey;
                try (var sender = FileSpool.open(senderDb, a, senderVault);
                        var receiver = FileSpool.open(receiverDb, b, receiverVault)) {
                    var defaults = receiver.policy();
                    assertTrue(defaults.autoAcceptBytes() == 25 * FileStoragePolicy.MIB, "auto acceptance threshold");
                    assertTrue(defaults.quotaBytes() == 2048 * FileStoragePolicy.MIB && defaults.retentionMillis() == 0,
                            "default quota/retention");
                    var phases = new LinkedHashMap<FileWorkProgress.Phase, Long>();
                    manifest = sender.prepareOutgoing(source, b, "application/octet-stream", (phase, done, total) -> {
                        assertTrue(total == original.length && done >= 0 && done <= total,
                                "invalid preparation progress");
                        Long previous = phases.put(phase, done);
                        assertTrue(previous == null || done >= previous, "preparation progress regressed");
                    });
                    assertTrue(
                            phases.keySet().stream().toList().equals(List.of(FileWorkProgress.Phase.HASHING,
                                    FileWorkProgress.Phase.ENCRYPTING, FileWorkProgress.Phase.VERIFYING)),
                            "preparation phases");
                    assertTrue(phases.values().stream().allMatch(done -> done == original.length),
                            "preparation byte counts");
                    long before = sender.usage().reservedBytes();
                    try {
                        assertThrows(InterruptedIOException.class, () -> sender.prepareOutgoing(source, b,
                                "application/octet-stream", (phase, done, total) -> {
                                    if (phase == FileWorkProgress.Phase.ENCRYPTING && done > 0)
                                        Thread.currentThread().interrupt();
                                }));
                    } finally {
                        Thread.interrupted();
                    }
                    assertTrue(sender.usage().reservedBytes() == before && sender.usage().transfers() == 1,
                            "interrupted preparation leaked reservation");
                    byte[] large = new byte[FileManifest.CHUNK_BYTES * 17 + 13];
                    new SecureRandom().nextBytes(large);
                    var batched = sender.prepareOutgoing(large, "batch.bin", b, "application/octet-stream",
                            FileWorkProgress.NONE);
                    var batchSnapshot = sender.snapshot(batched.transferId()).orElseThrow();
                    assertTrue(
                            batchSnapshot.state() == FileSpool.State.COMPLETE && batchSnapshot.receivedChunks() == 18
                                    && batchSnapshot.confirmedPlaintextBytes() == large.length,
                            "multi-batch preparation");
                    assertTrue(sender.outgoingManifest(batched.transferId()).orElseThrow().equals(batched),
                            "fast outgoing manifest");
                    assertTrue(sender.incomingManifest(batched.transferId()).isEmpty(), "outgoing exposed as incoming");
                    var window = sender.readCiphertextBatch(batched.transferId(), 4, 4);
                    assertTrue(window.size() == 4, "bounded read window size");
                    for (int i = 0; i < window.size(); i++)
                        assertTrue(
                                Arrays.equals(window.get(i),
                                        sender.readCiphertextBatch(batched.transferId(), 4 + i, 1).getFirst()),
                                "read window order and ciphertext");
                    var last = sender.readCiphertextBatch(batched.transferId(), 16, 2);
                    assertTrue(last.getLast().length == batched.ciphertextBytes(17), "read window partial final chunk");
                    assertThrows(IllegalArgumentException.class,
                            () -> sender.readCiphertextBatch(batched.transferId(), 0, 5));
                    assertThrows(IllegalArgumentException.class,
                            () -> sender.readCiphertextBatch(batched.transferId(), 17, 2));
                    assertThrows(IllegalArgumentException.class,
                            () -> sender.readCiphertextBatch(batched.transferId(), -1, 1));
                    var copied = sender.copyOutgoing(batched.transferId(), b, FileWorkProgress.NONE);
                    assertTrue(copied.sha256().equals(batched.sha256()) && copied.size() == large.length,
                            "multi-batch copy");
                    sender.verifyComplete(copied.transferId());
                    assertTrue(sender.discard(copied.transferId()) && sender.discard(batched.transferId()),
                            "batch cleanup");
                    assertTrue(sender.usage().reservedBytes() == before, "batch reservation accounting");
                    try {
                        assertThrows(InterruptedIOException.class, () -> sender.prepareOutgoing(large,
                                "interrupted.bin", b, "application/octet-stream", (phase, done, total) -> {
                                    if (phase == FileWorkProgress.Phase.ENCRYPTING
                                            && done >= 16L * FileManifest.CHUNK_BYTES)
                                        Thread.currentThread().interrupt();
                                }));
                    } finally {
                        Thread.interrupted();
                    }
                    assertTrue(sender.usage().reservedBytes() == before && sender.usage().transfers() == 1,
                            "committed batch cleanup after interruption");
                    Arrays.fill(large, (byte) 0);
                    var picture = new BufferedImage(1000, 100, BufferedImage.TYPE_INT_RGB);
                    var imageBytes = new ByteArrayOutputStream();
                    try (var stream = new MemoryCacheImageOutputStream(imageBytes)) {
                        assertTrue(ImageIO.write(picture, "png", stream), "PNG encoder");
                    } finally {
                        picture.flush();
                    }
                    var photo = sender.prepareOutgoing(imageBytes.toByteArray(), "preview.png", b, "image/png",
                            FileWorkProgress.NONE);
                    byte[] preview = sender.previewImage(photo.transferId(), 768);
                    try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(preview))) {
                        var readers = ImageIO.getImageReaders(stream);
                        assertTrue(readers.hasNext(), "preview decoder available");
                        var reader = readers.next();
                        try {
                            reader.setInput(stream, true, true);
                            var decoded = reader.read(0);
                            try {
                                assertTrue(decoded != null && decoded.getWidth() == 768 && decoded.getHeight() <= 100,
                                        "bounded preview dimensions");
                            } finally {
                                if (decoded != null)
                                    decoded.flush();
                            }
                        } finally {
                            reader.dispose();
                        }
                    } finally {
                        Arrays.fill(preview, (byte) 0);
                    }
                    assertTrue(sender.snapshot(photo.transferId()).orElseThrow().exportedAt() == 0,
                            "preview marked file exported");
                    assertTrue(sender.discard(photo.transferId()), "preview spool cleanup");
                    assertThrows(IOException.class, () -> sender.previewImage(manifest.transferId(), 768));
                    fileKey = sender.copyFileKey(manifest.transferId());
                    assertTrue(defaults.shouldAutoAccept(manifest, true) && !defaults.shouldAutoAccept(manifest, false),
                            "contact-only auto acceptance");
                    receiver.setPolicy(new FileStoragePolicy(defaults.autoAcceptBytes(), 1, 0));
                    assertThrows(IOException.class, () -> receiver.acceptIncoming(manifest, fileKey));
                    assertTrue(receiver.usage().transfers() == 0, "failed reservation leaked");
                    receiver.setPolicy(defaults);
                    receiver.acceptIncoming(manifest, fileKey);
                    assertTrue(receiver.incomingManifest(manifest.transferId()).orElseThrow().equals(manifest),
                            "fast incoming manifest");
                    assertTrue(receiver.outgoingManifest(manifest.transferId()).isEmpty(),
                            "incoming exposed as outgoing");
                    long reserved = receiver.usage().reservedBytes();
                    receiver.acceptIncoming(manifest, fileKey);
                    assertTrue(receiver.usage().reservedBytes() == reserved && receiver.usage().transfers() == 1,
                            "duplicate offer consumed quota");
                    byte[] wrong = FileChunkCipher.generateKey();
                    assertThrows(GeneralSecurityException.class, () -> receiver.acceptIncoming(manifest, wrong));
                    Arrays.fill(wrong, (byte) 0);
                    assertThrows(IOException.class, () -> receiver.complete(manifest.transferId()));
                    assertThrows(IOException.class, () -> receiver.readCiphertextBatch(manifest.transferId(), 0, 2));
                    byte[] tail = sender.readCiphertextBatch(manifest.transferId(), 1, 1).getFirst();
                    var messages = new MessageStorage(receiverDb);
                    long now = System.currentTimeMillis();
                    messages.recordFileOffer(new Message(manifest.transferId(), a, b, new byte[] { 1 },
                            new byte[] { 2 }, now, "RECEIVED", false, true), now, null);
                    messages.recordFileDecision(new Message(UUID.randomUUID().toString(), b, a, new byte[0],
                            new byte[] { 2 }, now, "QUEUED", false, true), manifest.transferId(), true);
                    byte[] corrupt = sender.readCiphertextBatch(manifest.transferId(), 0, 1).getFirst();
                    corrupt[corrupt.length - 1] ^= 1;
                    assertThrows(GeneralSecurityException.class,
                            () -> receiver.appendDirectBatch(manifest.transferId(), a, manifest.size(),
                                    List.<FileSpool.IncomingChunk>of(new FileSpool.IncomingChunk(1, tail),
                                            new FileSpool.IncomingChunk(0, corrupt))));
                    assertTrue(receiver.receivedChunks(manifest.transferId()).isEmpty(), "invalid batch committed");
                    assertTrue(receiver.appendIncoming(manifest.transferId(), 1, tail), "out-of-order chunk rejected");
                    assertTrue(!receiver.appendIncoming(manifest.transferId(), 1, tail), "duplicate inserted");
                    assertTrue(receiver.snapshot(manifest.transferId()).orElseThrow().confirmedPlaintextBytes() == 31,
                            "progress counted retry");
                    byte[] broken = sender.readCiphertextBatch(manifest.transferId(), 0, 1).getFirst();
                    broken[broken.length - 1] ^= 1;
                    assertThrows(GeneralSecurityException.class,
                            () -> receiver.appendIncoming(manifest.transferId(), 0, broken));
                    assertTrue(receiver.receivedChunks(manifest.transferId()).cardinality() == 1,
                            "tampered chunk stored");
                    receiver.setPolicy(new FileStoragePolicy(defaults.autoAcceptBytes(), 0, 0));
                    assertTrue(receiver.usage().reservedBytes() == reserved, "quota reduction evicted file");
                }
                receiverVault.lock();
                receiverVault.unlock(password.clone());
                try (var sender = FileSpool.open(senderDb, a, senderVault);
                        var receiver = FileSpool.open(receiverDb, b, receiverVault)) {
                    assertTrue(receiver.receivedChunks(manifest.transferId()).get(1), "restart lost chunk");
                    assertTrue(receiver.policy().quotaBytes() == 0, "restart lost settings");
                    assertTrue(Arrays.equals(receiver.copyFileKey(manifest.transferId()), fileKey),
                            "restart lost file key");
                    var received = receiver.appendDirectBatch(manifest.transferId(), a, manifest.size(),
                            List.<FileSpool.IncomingChunk>of(
                                    new FileSpool.IncomingChunk(0,
                                            sender.readCiphertextBatch(manifest.transferId(), 0, 1).getFirst()),
                                    new FileSpool.IncomingChunk(1,
                                            sender.readCiphertextBatch(manifest.transferId(), 1, 1).getFirst())));
                    assertTrue(received.inserted() == 1 && received.proofs().size() == 2,
                            "batch duplicate or quota accounting");
                    assertTrue(
                            FileProof.verify(manifest, fileKey, true, 0, received.proofs().get(0))
                                    && FileProof.verify(manifest, fileKey, true, 1, received.proofs().get(1)),
                            "batch durable proofs");
                    receiver.complete(manifest.transferId());
                    assertTrue(
                            receiver.snapshot(manifest.transferId()).orElseThrow().state() == FileSpool.State.COMPLETE,
                            "file not completed");
                    assertTrue(receiver.snapshot(manifest.transferId()).orElseThrow()
                            .confirmedPlaintextBytes() == original.length, "incorrect final byte count");
                    Path export = directory.resolve("export.bin");
                    Path interruptedExport = directory.resolve("interrupted.bin");
                    try {
                        assertThrows(InterruptedIOException.class, () -> receiver.export(manifest.transferId(),
                                interruptedExport, (phase, done, total) -> {
                                    if (done > 0)
                                        Thread.currentThread().interrupt();
                                }));
                    } finally {
                        Thread.interrupted();
                    }
                    assertTrue(!Files.exists(interruptedExport), "interrupted export left partial output");
                    assertTrue(receiver.snapshot(manifest.transferId()).orElseThrow().exportedAt() == 0,
                            "interrupted export marked saved");
                    var exportedBytes = new AtomicLong();
                    receiver.export(manifest.transferId(), export, (phase, done, total) -> {
                        assertTrue(phase == FileWorkProgress.Phase.EXPORTING && total == original.length,
                                "export progress phase");
                        assertTrue(done >= exportedBytes.get() && done <= total, "export progress regressed");
                        exportedBytes.set(done);
                    });
                    assertTrue(exportedBytes.get() == original.length, "export final byte count");
                    assertTrue(Arrays.equals(Files.readAllBytes(export), original), "export mismatch");
                    assertThrows(FileAlreadyExistsException.class,
                            () -> receiver.export(manifest.transferId(), export, FileWorkProgress.NONE));
                    assertTrue(receiver.snapshot(manifest.transferId()).isPresent(), "export removed temporary file");
                    assertTrue(receiver.cleanupExpired(Long.MAX_VALUE) == 0, "default retention deleted file");
                    assertTrue(receiver.snapshot(manifest.transferId()).orElseThrow().exportedAt() > 0,
                            "export marker missing");
                    receiver.setPolicy(
                            new FileStoragePolicy(25 * FileStoragePolicy.MIB, FileStoragePolicy.DEFAULT_QUOTA, 1000));
                    var empty = new FileManifest(UUID.randomUUID().toString(), a, b, System.currentTimeMillis(),
                            "empty.txt", "text/plain", 0,
                            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
                    byte[] emptyKey = FileChunkCipher.generateKey();
                    try {
                        receiver.acceptIncoming(empty, emptyKey);
                        receiver.complete(empty.transferId());
                    } finally {
                        Arrays.fill(emptyKey, (byte) 0);
                    }
                    assertTrue(receiver.cleanupExpired(System.currentTimeMillis() + 2000) == 1,
                            "configured expiry failed");
                    assertTrue(receiver.snapshot(empty.transferId()).isEmpty(), "unsaved expired file retained");
                    assertTrue(receiver.snapshot(manifest.transferId()).isPresent(), "saved spool expired");
                    assertTrue(receiver.usage().transfers() == 1, "expired quota not released");
                    assertTrue(receiver.discard(manifest.transferId()), "saved spool manual discard failed");
                    assertTrue(receiver.usage().reservedBytes() == 0, "discard did not release quota");
                    assertTrue(Arrays.equals(Files.readAllBytes(export), original), "export removed by cleanup");
                    assertTrue(sender.snapshot(manifest.transferId()).isPresent(), "sender spool lost");
                    assertTrue(sender.discard(manifest.transferId()) && sender.usage().reservedBytes() == 0,
                            "manual discard failed");
                } finally {
                    Arrays.fill(fileKey, (byte) 0);
                }
            } finally {
                Arrays.fill(password, '\0');
            }
        } finally {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
    }
}
