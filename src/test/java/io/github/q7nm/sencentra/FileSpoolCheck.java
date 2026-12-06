package io.github.q7nm.sencentra;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileProof;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.storage.FileStoragePolicy;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Comparator;

public final class FileSpoolCheck {

        public static void main(String[] args) throws Exception {
                Path directory = Files.createTempDirectory("sencentra-spool-check-");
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
                                        check(defaults.autoAcceptBytes() == 25 * FileStoragePolicy.MIB,
                                                        "auto acceptance threshold");
                                        check(defaults.quotaBytes() == 2048 * FileStoragePolicy.MIB
                                                        && defaults.retentionMillis() == 0,
                                                        "default quota/retention");
                                        var phases = new LinkedHashMap<FileWorkProgress.Phase, Long>();
                                        manifest = sender.prepareOutgoing(source, b, "application/octet-stream",
                                                        (phase, done, total) -> {
                                                                check(total == original.length && done >= 0
                                                                                && done <= total,
                                                                                "invalid preparation progress");
                                                                Long previous = phases.put(phase, done);
                                                                check(previous == null || done >= previous,
                                                                                "preparation progress regressed");
                                                        });
                                        check(phases.keySet().stream().toList()
                                                        .equals(List.of(FileWorkProgress.Phase.HASHING,
                                                                        FileWorkProgress.Phase.ENCRYPTING,
                                                                        FileWorkProgress.Phase.VERIFYING)),
                                                        "preparation phases");
                                        check(phases.values().stream().allMatch(done -> done == original.length),
                                                        "preparation byte counts");
                                        long before = sender.usage().reservedBytes();
                                        try {
                                                reject(InterruptedIOException.class,
                                                                () -> sender.prepareOutgoing(source, b,
                                                                                "application/octet-stream",
                                                                                (phase, done, total) -> {
                                                                                        if (phase == FileWorkProgress.Phase.ENCRYPTING
                                                                                                        && done > 0)
                                                                                                Thread.currentThread()
                                                                                                                .interrupt();
                                                                                }));
                                        } finally {
                                                Thread.interrupted();
                                        }
                                        check(sender.usage().reservedBytes() == before
                                                        && sender.usage().transfers() == 1,
                                                        "interrupted preparation leaked reservation");
                                        byte[] large = new byte[FileManifest.CHUNK_BYTES * 17 + 13];
                                        new SecureRandom().nextBytes(large);
                                        long started = System.nanoTime();
                                        var batched = sender.prepareOutgoing(large, "batch.bin", b,
                                                        "application/octet-stream");
                                        long elapsed = System.nanoTime() - started;
                                        var batchSnapshot = sender.snapshot(batched.transferId()).orElseThrow();
                                        check(batchSnapshot.state() == FileSpool.State.COMPLETE
                                                        && batchSnapshot.receivedChunks() == 18
                                                        && batchSnapshot.confirmedPlaintextBytes() == large.length,
                                                        "multi-batch preparation");
                                        check(sender.outgoingManifest(batched.transferId()).orElseThrow()
                                                        .equals(batched),
                                                        "fast outgoing manifest");
                                        check(sender.incomingManifest(batched.transferId()).isEmpty(),
                                                        "outgoing exposed as incoming");
                                        var window = sender.readCiphertextBatch(batched.transferId(), 4, 4);
                                        check(window.size() == 4, "bounded read window size");
                                        for (int i = 0; i < window.size(); i++)
                                                check(Arrays.equals(window.get(i),
                                                                sender.readCiphertext(batched.transferId(), 4 + i)),
                                                                "read window order and ciphertext");
                                        var last = sender.readCiphertextBatch(batched.transferId(), 16, 2);
                                        check(last.getLast().length == batched.ciphertextBytes(17),
                                                        "read window partial final chunk");
                                        reject(IllegalArgumentException.class,
                                                        () -> sender.readCiphertextBatch(batched.transferId(), 0, 5));
                                        reject(IllegalArgumentException.class,
                                                        () -> sender.readCiphertextBatch(batched.transferId(), 17, 2));
                                        reject(IllegalArgumentException.class,
                                                        () -> sender.readCiphertextBatch(batched.transferId(), -1, 1));
                                        var copied = sender.copyOutgoing(batched.transferId(), b,
                                                        FileWorkProgress.NONE);
                                        check(copied.sha256().equals(batched.sha256()) && copied.size() == large.length,
                                                        "multi-batch copy");
                                        sender.verifyComplete(copied.transferId());
                                        check(sender.discard(copied.transferId())
                                                        && sender.discard(batched.transferId()), "batch cleanup");
                                        check(sender.usage().reservedBytes() == before, "batch reservation accounting");
                                        try {
                                                reject(InterruptedIOException.class,
                                                                () -> sender.prepareOutgoing(large, "interrupted.bin",
                                                                                b, "application/octet-stream",
                                                                                (phase, done, total) -> {
                                                                                        if (phase == FileWorkProgress.Phase.ENCRYPTING
                                                                                                        && done >= 16L * FileManifest.CHUNK_BYTES)
                                                                                                Thread.currentThread()
                                                                                                                .interrupt();
                                                                                }));
                                        } finally {
                                                Thread.interrupted();
                                        }
                                        check(sender.usage().reservedBytes() == before
                                                        && sender.usage().transfers() == 1,
                                                        "committed batch cleanup after interruption");
                                        System.out.printf(Locale.ROOT,
                                                        "Sencentra file preparation sample: %.2f MiB/s (%d bytes)%n",
                                                        large.length / 1048576.0 / Math.max(0.000001, elapsed / 1e9),
                                                        large.length);
                                        Arrays.fill(large, (byte) 0);
                                        var picture = new BufferedImage(1000, 100, BufferedImage.TYPE_INT_RGB);
                                        var imageBytes = new ByteArrayOutputStream();
                                        try (var stream = new MemoryCacheImageOutputStream(imageBytes)) {
                                                check(ImageIO.write(picture, "png", stream), "PNG encoder");
                                        } finally {
                                                picture.flush();
                                        }
                                        var photo = sender.prepareOutgoing(imageBytes.toByteArray(), "preview.png", b,
                                                        "image/png");
                                        byte[] preview = sender.previewImage(photo.transferId());
                                        try (var stream = new MemoryCacheImageInputStream(
                                                        new ByteArrayInputStream(preview))) {
                                                var readers = ImageIO.getImageReaders(stream);
                                                check(readers.hasNext(), "preview decoder available");
                                                var reader = readers.next();
                                                try {
                                                        reader.setInput(stream, true, true);
                                                        var decoded = reader.read(0);
                                                        try {
                                                                check(decoded != null && decoded.getWidth() == 768
                                                                                && decoded.getHeight() <= 100,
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
                                        check(sender.snapshot(photo.transferId()).orElseThrow().exportedAt() == 0,
                                                        "preview marked file exported");
                                        check(sender.discard(photo.transferId()), "preview spool cleanup");
                                        reject(IOException.class, () -> sender.previewImage(manifest.transferId()));
                                        fileKey = sender.copyFileKey(manifest.transferId());
                                        check(defaults.shouldAutoAccept(manifest, true)
                                                        && !defaults.shouldAutoAccept(manifest, false),
                                                        "contact-only auto acceptance");
                                        receiver.setPolicy(new FileStoragePolicy(defaults.autoAcceptBytes(), 1, 0));
                                        reject(IOException.class, () -> receiver.acceptIncoming(manifest, fileKey));
                                        check(receiver.usage().transfers() == 0, "failed reservation leaked");
                                        receiver.setPolicy(defaults);
                                        receiver.acceptIncoming(manifest, fileKey);
                                        check(receiver.incomingManifest(manifest.transferId()).orElseThrow()
                                                        .equals(manifest),
                                                        "fast incoming manifest");
                                        check(receiver.outgoingManifest(manifest.transferId()).isEmpty(),
                                                        "incoming exposed as outgoing");
                                        long reserved = receiver.usage().reservedBytes();
                                        receiver.acceptIncoming(manifest, fileKey);
                                        check(receiver.usage().reservedBytes() == reserved
                                                        && receiver.usage().transfers() == 1,
                                                        "duplicate offer consumed quota");
                                        byte[] wrong = FileChunkCipher.generateKey();
                                        reject(GeneralSecurityException.class,
                                                        () -> receiver.acceptIncoming(manifest, wrong));
                                        Arrays.fill(wrong, (byte) 0);
                                        reject(IOException.class, () -> receiver.complete(manifest.transferId()));
                                        reject(IOException.class, () -> receiver
                                                        .readCiphertextBatch(manifest.transferId(), 0, 2));
                                        byte[] tail = sender.readCiphertext(manifest.transferId(), 1);
                                        var messages = new MessageStorage(receiverDb);
                                        long now = System.currentTimeMillis();
                                        messages.recordFileOffer(new Message(manifest.transferId(), a, b,
                                                        new byte[] { 1 },
                                                        new byte[] { 2 }, now, "RECEIVED", false, true));
                                        messages.recordFileDecision(
                                                        new Message(UUID.randomUUID().toString(), b, a, new byte[0],
                                                                        new byte[] { 2 }, now, "QUEUED", false, true),
                                                        manifest.transferId(), true);
                                        byte[] corrupt = sender.readCiphertext(manifest.transferId(), 0);
                                        corrupt[corrupt.length - 1] ^= 1;
                                        reject(GeneralSecurityException.class, () -> receiver.appendDirectBatch(
                                                        manifest.transferId(), a,
                                                        manifest.size(),
                                                        List.<FileSpool.IncomingChunk>of(
                                                                        new FileSpool.IncomingChunk(1, tail),
                                                                        new FileSpool.IncomingChunk(0, corrupt))));
                                        check(receiver.receivedChunks(manifest.transferId()).isEmpty(),
                                                        "invalid batch committed");
                                        check(receiver.append(manifest.transferId(), 1, tail),
                                                        "out-of-order chunk rejected");
                                        check(!receiver.append(manifest.transferId(), 1, tail), "duplicate inserted");
                                        check(receiver.snapshot(manifest.transferId()).orElseThrow()
                                                        .confirmedPlaintextBytes() == 31,
                                                        "progress counted retry");
                                        byte[] broken = sender.readCiphertext(manifest.transferId(), 0);
                                        broken[broken.length - 1] ^= 1;
                                        reject(GeneralSecurityException.class,
                                                        () -> receiver.append(manifest.transferId(), 0, broken));
                                        check(receiver.receivedChunks(manifest.transferId()).cardinality() == 1,
                                                        "tampered chunk stored");
                                        receiver.setPolicy(new FileStoragePolicy(defaults.autoAcceptBytes(), 0, 0));
                                        check(receiver.usage().reservedBytes() == reserved,
                                                        "quota reduction evicted file");
                                }
                                receiverVault.lock();
                                receiverVault.unlock(password.clone());
                                try (var sender = FileSpool.open(senderDb, a, senderVault);
                                                var receiver = FileSpool.open(receiverDb, b, receiverVault)) {
                                        check(receiver.receivedChunks(manifest.transferId()).get(1),
                                                        "restart lost chunk");
                                        check(receiver.policy().quotaBytes() == 0, "restart lost settings");
                                        check(Arrays.equals(receiver.copyFileKey(manifest.transferId()), fileKey),
                                                        "restart lost file key");
                                        var received = receiver.appendDirectBatch(manifest.transferId(), a,
                                                        manifest.size(),
                                                        List.<FileSpool.IncomingChunk>of(
                                                                        new FileSpool.IncomingChunk(0,
                                                                                        sender.readCiphertext(manifest
                                                                                                        .transferId(),
                                                                                                        0)),
                                                                        new FileSpool.IncomingChunk(1,
                                                                                        sender.readCiphertext(manifest
                                                                                                        .transferId(),
                                                                                                        1))));
                                        check(received.inserted() == 1 && received.proofs().size() == 2,
                                                        "batch duplicate or quota accounting");
                                        check(FileProof.verify(manifest, fileKey, true, 0, received.proofs().get(0))
                                                        && FileProof.verify(manifest, fileKey, true, 1,
                                                                        received.proofs().get(1)),
                                                        "batch durable proofs");
                                        receiver.complete(manifest.transferId());
                                        check(receiver.snapshot(manifest.transferId()).orElseThrow()
                                                        .state() == FileSpool.State.COMPLETE,
                                                        "file not completed");
                                        check(receiver.snapshot(manifest.transferId()).orElseThrow()
                                                        .confirmedPlaintextBytes() == original.length,
                                                        "incorrect final byte count");
                                        Path export = directory.resolve("export.bin");
                                        Path interruptedExport = directory.resolve("interrupted.bin");
                                        try {
                                                reject(InterruptedIOException.class,
                                                                () -> receiver.export(manifest.transferId(),
                                                                                interruptedExport,
                                                                                (phase, done, total) -> {
                                                                                        if (done > 0)
                                                                                                Thread.currentThread()
                                                                                                                .interrupt();
                                                                                }));
                                        } finally {
                                                Thread.interrupted();
                                        }
                                        check(!Files.exists(interruptedExport),
                                                        "interrupted export left partial output");
                                        check(receiver.snapshot(manifest.transferId()).orElseThrow().exportedAt() == 0,
                                                        "interrupted export marked saved");
                                        var exportedBytes = new AtomicLong();
                                        receiver.export(manifest.transferId(), export, (phase, done, total) -> {
                                                check(phase == FileWorkProgress.Phase.EXPORTING
                                                                && total == original.length,
                                                                "export progress phase");
                                                check(done >= exportedBytes.get() && done <= total,
                                                                "export progress regressed");
                                                exportedBytes.set(done);
                                        });
                                        check(exportedBytes.get() == original.length, "export final byte count");
                                        check(Arrays.equals(Files.readAllBytes(export), original), "export mismatch");
                                        reject(FileAlreadyExistsException.class,
                                                        () -> receiver.export(manifest.transferId(), export));
                                        check(receiver.snapshot(manifest.transferId()).isPresent(),
                                                        "export removed temporary file");
                                        check(receiver.cleanupExpired(Long.MAX_VALUE) == 0,
                                                        "default retention deleted file");
                                        check(receiver.snapshot(manifest.transferId()).orElseThrow().exportedAt() > 0,
                                                        "export marker missing");
                                        receiver.setPolicy(new FileStoragePolicy(25 * FileStoragePolicy.MIB,
                                                        FileStoragePolicy.DEFAULT_QUOTA, 1000));
                                        var empty = new FileManifest(UUID.randomUUID().toString(), a, b,
                                                        System.currentTimeMillis(), "empty.txt", "text/plain", 0,
                                                        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
                                        byte[] emptyKey = FileChunkCipher.generateKey();
                                        try {
                                                receiver.acceptIncoming(empty, emptyKey);
                                                receiver.complete(empty.transferId());
                                        } finally {
                                                Arrays.fill(emptyKey, (byte) 0);
                                        }
                                        check(receiver.cleanupExpired(System.currentTimeMillis() + 2000) == 1,
                                                        "configured expiry failed");
                                        check(receiver.snapshot(empty.transferId()).isEmpty(),
                                                        "unsaved expired file retained");
                                        check(receiver.snapshot(manifest.transferId()).isPresent(),
                                                        "saved spool expired");
                                        check(receiver.usage().transfers() == 1, "expired quota not released");
                                        check(receiver.discard(manifest.transferId()),
                                                        "saved spool manual discard failed");
                                        check(receiver.usage().reservedBytes() == 0, "discard did not release quota");
                                        check(Arrays.equals(Files.readAllBytes(export), original),
                                                        "export removed by cleanup");
                                        check(sender.snapshot(manifest.transferId()).isPresent(), "sender spool lost");
                                        check(sender.discard(manifest.transferId())
                                                        && sender.usage().reservedBytes() == 0,
                                                        "manual discard failed");
                                } finally {
                                        Arrays.fill(fileKey, (byte) 0);
                                }
                        } finally {
                                Arrays.fill(password, '\0');
                        }
                        System.out.println("Sencentra encrypted file spool checks passed");
                        System.out.println(
                                        "Sencentra local file preparation, export progress and interruption cleanup checks passed");
                } finally {
                        try (var paths = Files.walk(directory)) {
                                for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(path);
                        }
                }
        }

        private static void check(boolean condition, String reason) {
                if (!condition)
                        throw new AssertionError(reason);
        }

        private static void reject(Class<? extends Exception> expected, Action action) throws Exception {
                try {
                        action.run();
                } catch (Exception exception) {
                        if (expected.isInstance(exception))
                                return;
                        throw exception;
                }
                throw new AssertionError("Expected " + expected.getSimpleName());
        }

        @FunctionalInterface
        private interface Action {

                void run() throws Exception;
        }
}
