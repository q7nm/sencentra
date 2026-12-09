package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.model.FileWorkProgress.Phase;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.storage.FileStoragePolicy;
import io.github.q7nm.sencentra.storage.DatabaseManager;

@Tag("component")
@Tag("file-spool")
@Timeout(180)
final class FileSpoolConcurrencyTest {

    private static final String LOCAL = "a".repeat(64);
    private static final String REMOTE = "b".repeat(64);
    private static final String MEDIA = "application/octet-stream";
    private static final long TIMEOUT = 15;

    private static final class Gate implements FileWorkProgress {

        private final Phase target;
        private final boolean cancel;
        private final AtomicBoolean entered = new AtomicBoolean();
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        Gate(Phase target, boolean cancel) {
            this.target = target;
            this.cancel = cancel;
        }

        @Override
        public void update(Phase phase, long done, long total) {
            if (phase != target || done <= 0 || !entered.compareAndSet(false, true))
                return;
            reached.countDown();
            try {
                await(released);
                if (cancel)
                    Thread.currentThread().interrupt();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Gate interrupted", exception);
            }
        }

        void awaitReached() throws InterruptedException {
            await(reached);
        }

        void release() {
            released.countDown();
        }
    }

    @Test
    void serializesConcurrentSpoolOperations(@TempDir Path directory) throws Exception {
        try {
            var database = new DatabaseManager(directory.resolve("spool.db"));
            database.initialize();
            byte[] data = new byte[FileManifest.CHUNK_BYTES + 31];
            new Random(17L).nextBytes(data);
            byte[] key = FileChunkCipher.generateKey();
            try (var spool = new FileSpool(database, LOCAL, key)) {
                Arrays.fill(key, (byte) 0);
                checkIndependentOperations(spool, database, data);
                checkAppendDuringExport(spool, database, data, directory);
                checkBatchBoundaryIntegrity(spool, database, data, directory);
                checkConcurrentDuplicate(spool, database, data);
                checkReentrantCallback(spool, database, data);
                checkQuota(spool, database, data);
                checkCancelledPreparation(spool, database, data);
                checkDiscardDuringExport(spool, database, data, directory);
                checkCleanupDuringCopy(spool, database, data);
                checkCloseDuringExport(spool, data, directory);
            } finally {
                Arrays.fill(key, (byte) 0);
                Arrays.fill(data, (byte) 0);
            }
        } finally {
            List<Path> paths;
            try (var stream = Files.walk(directory)) {
                paths = stream.sorted(Comparator.reverseOrder()).toList();
            }
            for (Path path : paths)
                Files.delete(path);
        }
    }

    private static FileManifest prepare(FileSpool spool, byte[] data) throws Exception {
        return spool.prepareOutgoing(data, "fixture.bin", REMOTE, MEDIA, FileWorkProgress.NONE);
    }

    private static void checkIndependentOperations(FileSpool spool, DatabaseManager database, byte[] data)
            throws Exception {
        FileManifest fixture = prepare(spool, data);
        byte[] expected = spool.readCiphertextBatch(fixture.transferId(), 0, 1).getFirst();
        var gate = new Gate(Phase.HASHING, false);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<FileManifest> preparation = executor
                    .submit(() -> spool.prepareOutgoing(data, "independent.bin", REMOTE, MEDIA, gate));
            FileManifest independent;
            try {
                gate.awaitReached();
                independent = executor.submit(() -> {
                    assertTrue(
                            Arrays.equals(expected, spool.readCiphertextBatch(fixture.transferId(), 0, 1).getFirst()),
                            "Independent read changed ciphertext");
                    return prepare(spool, data);
                }).get(5, TimeUnit.SECONDS);
                assertTrue(!preparation.isDone(), "Preparation escaped its gate");
            } finally {
                gate.release();
            }
            FileManifest result = preparation.get(TIMEOUT, TimeUnit.SECONDS);
            spool.verifyComplete(result.transferId());
            spool.verifyComplete(independent.transferId());
            assertTrue(spool.discard(fixture.transferId()) && spool.discard(result.transferId())
                    && spool.discard(independent.transferId()), "Independent fixtures not removed");
        }
        checkEmpty(spool, database);
    }

    private static void checkAppendDuringExport(FileSpool spool, DatabaseManager database, byte[] data, Path directory)
            throws Exception {
        byte[] source = Arrays.copyOf(data, 17 * FileManifest.CHUNK_BYTES + 31);
        FileManifest exported = prepare(spool, source);
        byte[] plain = Arrays.copyOf(data, FileManifest.CHUNK_BYTES);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(plain));
        var incoming = new FileManifest(UUID.randomUUID().toString(), REMOTE, LOCAL, System.currentTimeMillis(),
                "export-probe.bin", MEDIA, plain.length, digest);
        byte[] key = FileChunkCipher.generateKey();
        byte[] encrypted;
        try (var cipher = new FileChunkCipher(incoming, key)) {
            spool.acceptIncoming(incoming, key);
            FileSpoolFixtures.recordAcceptance(database, incoming);
            encrypted = cipher.encrypt(0, plain);
        } finally {
            Arrays.fill(key, (byte) 0);
            Arrays.fill(plain, (byte) 0);
        }

        Path output = directory.resolve("concurrent-export.bin");
        var gate = new Gate(Phase.EXPORTING, false);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<Void> export = executor.submit(() -> {
                spool.export(exported.transferId(), output, gate);
                return null;
            });
            try {
                gate.awaitReached();
                assertTrue(executor.submit(() -> spool.appendIncoming(incoming.transferId(), 0, encrypted)).get(3,
                        TimeUnit.SECONDS), "Independent append did not commit during export");
                assertTrue(!export.isDone(), "Export escaped its gate");
            } finally {
                gate.release();
            }
            export.get(TIMEOUT, TimeUnit.SECONDS);
        }
        assertTrue(Arrays.equals(source, Files.readAllBytes(output)), "Batched export changed bytes");
        spool.complete(incoming.transferId());
        spool.verifyComplete(incoming.transferId());
        assertTrue(spool.discard(exported.transferId()) && spool.discard(incoming.transferId()),
                "Concurrent export fixtures not removed");
        checkEmpty(spool, database);
    }

    private static void checkBatchBoundaryIntegrity(FileSpool spool, DatabaseManager database, byte[] data,
            Path directory) throws Exception {
        byte[] source = Arrays.copyOf(data, 16 * FileManifest.CHUNK_BYTES);
        FileManifest manifest = prepare(spool, source);
        String id = manifest.transferId();
        Path valid = directory.resolve("boundary-valid.bin");
        spool.export(id, valid, FileWorkProgress.NONE);
        assertTrue(Arrays.equals(source, Files.readAllBytes(valid)), "Exact batch export changed bytes");

        try (var connection = database.getConnection(); var insert = connection.prepareStatement("""
                INSERT INTO file_spool_chunks(transfer_id,chunk_index,ciphertext)
                SELECT transfer_id,16,ciphertext FROM file_spool_chunks
                WHERE transfer_id=? AND chunk_index=0
                """)) {
            insert.setString(1, id);
            assertTrue(insert.executeUpdate() == 1, "Extra chunk fixture not inserted");
        }
        Path extra = directory.resolve("boundary-extra.bin");
        try {
            spool.export(id, extra, FileWorkProgress.NONE);
            throw new AssertionError("Extra chunk after full batch was accepted");
        } catch (GeneralSecurityException expected) {
            assertTrue(!Files.exists(extra), "Failed export left output");
        }
        try (var connection = database.getConnection(); var delete = connection.prepareStatement("""
                DELETE FROM file_spool_chunks WHERE transfer_id=? AND chunk_index IN (15,16)
                """)) {
            delete.setString(1, id);
            assertTrue(delete.executeUpdate() == 2, "Missing chunk fixture not created");
        }
        Path missing = directory.resolve("boundary-missing.bin");
        try {
            spool.export(id, missing, FileWorkProgress.NONE);
            throw new AssertionError("Missing chunk at batch boundary was accepted");
        } catch (EOFException expected) {
            assertTrue(!Files.exists(missing), "Failed export left output");
        }
        assertTrue(spool.discard(id), "Batch boundary fixture not removed");
        checkEmpty(spool, database);
    }

    private static void checkConcurrentDuplicate(FileSpool spool, DatabaseManager database, byte[] data)
            throws Exception {
        byte[] plain = Arrays.copyOf(data, FileManifest.CHUNK_BYTES);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(plain));
        var manifest = new FileManifest(UUID.randomUUID().toString(), REMOTE, LOCAL, System.currentTimeMillis(),
                "duplicate.bin", MEDIA, plain.length, digest);
        byte[] key = FileChunkCipher.generateKey();
        byte[] encrypted;
        try (var cipher = new FileChunkCipher(manifest, key)) {
            spool.acceptIncoming(manifest, key);
            FileSpoolFixtures.recordAcceptance(database, manifest);
            encrypted = cipher.encrypt(0, plain);
        } finally {
            Arrays.fill(key, (byte) 0);
            Arrays.fill(plain, (byte) 0);
        }
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<Boolean> first = executor.submit(() -> appendAfterGate(spool, manifest, encrypted, ready, start));
            Future<Boolean> second = executor.submit(() -> appendAfterGate(spool, manifest, encrypted, ready, start));
            try {
                await(ready);
            } finally {
                start.countDown();
            }
            assertTrue(first.get(TIMEOUT, TimeUnit.SECONDS) != second.get(TIMEOUT, TimeUnit.SECONDS),
                    "Concurrent duplicate chunk must be inserted exactly once");
        }
        spool.complete(manifest.transferId());
        spool.verifyComplete(manifest.transferId());
        assertTrue(spool.discard(manifest.transferId()), "Duplicate fixture not removed");
        checkEmpty(spool, database);
    }

    private static boolean appendAfterGate(FileSpool spool, FileManifest manifest, byte[] encrypted,
            CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        await(start);
        return spool.appendIncoming(manifest.transferId(), 0, encrypted);
    }

    private static void checkReentrantCallback(FileSpool spool, DatabaseManager database, byte[] data)
            throws Exception {
        try {
            spool.prepareOutgoing(data, "reentrant.bin", REMOTE, MEDIA, (phase, done, total) -> spool.close());
            throw new AssertionError("Reentrant close succeeded");
        } catch (IllegalStateException expected) {
            assertTrue("Reentrant file spool operation".equals(expected.getMessage()), "Unexpected reentrant failure");
        }
        checkEmpty(spool, database);
    }

    private static void checkQuota(FileSpool spool, DatabaseManager database, byte[] data) throws Exception {
        FileManifest fixture = prepare(spool, data);
        long capacity = spool.usage().reservedBytes();
        assertTrue(spool.discard(fixture.transferId()), "Quota fixture not removed");
        var defaults = spool.policy();
        spool.setPolicy(new FileStoragePolicy(defaults.autoAcceptBytes(), capacity, defaults.retentionMillis()));
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<Boolean> first = executor.submit(() -> prepareWithinQuota(spool, data, ready, start));
            Future<Boolean> second = executor.submit(() -> prepareWithinQuota(spool, data, ready, start));
            try {
                await(ready);
            } finally {
                start.countDown();
            }
            assertTrue(first.get(TIMEOUT, TimeUnit.SECONDS) != second.get(TIMEOUT, TimeUnit.SECONDS),
                    "Exactly one preparation must reserve the available quota");
        }
        assertTrue(spool.usage().transfers() == 1 && spool.usage().reservedBytes() == capacity,
                "Concurrent quota reservation changed accounting");
        assertTrue(spool.discardUnpublishedOutgoing() == 1, "Quota winner not removed");
        spool.setPolicy(defaults);
        checkEmpty(spool, database);
    }

    private static boolean prepareWithinQuota(FileSpool spool, byte[] data, CountDownLatch ready, CountDownLatch start)
            throws Exception {
        ready.countDown();
        await(start);
        try {
            spool.verifyComplete(prepare(spool, data).transferId());
            return true;
        } catch (IOException exception) {
            if (!"Insufficient local file storage capacity".equals(exception.getMessage()))
                throw exception;
            return false;
        }
    }

    private static void checkCancelledPreparation(FileSpool spool, DatabaseManager database, byte[] data)
            throws Exception {
        var gate = new Gate(Phase.VERIFYING, true);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<Boolean> cancelled = executor.submit(() -> {
                try {
                    spool.prepareOutgoing(data, "cancel.bin", REMOTE, MEDIA, gate);
                    return false;
                } catch (InterruptedIOException expected) {
                    return true;
                } finally {
                    Thread.interrupted();
                }
            });
            Future<FileManifest> survivor;
            try {
                gate.awaitReached();
                var started = new CountDownLatch(1);
                survivor = executor.submit(() -> {
                    started.countDown();
                    return prepare(spool, data);
                });
                await(started);
            } finally {
                gate.release();
            }
            assertTrue(cancelled.get(TIMEOUT, TimeUnit.SECONDS), "Interrupted preparation succeeded");
            FileManifest manifest = survivor.get(TIMEOUT, TimeUnit.SECONDS);
            spool.verifyComplete(manifest.transferId());
            var snapshot = spool.snapshot(manifest.transferId()).orElseThrow();
            var usage = spool.usage();
            assertTrue(
                    usage.transfers() == 1 && usage.reservedBytes() == snapshot.reservedBytes()
                            && usage.storedBytes() == snapshot.storedBytes(),
                    "Cancellation leaked or removed reservation");
            assertTrue(spool.discard(manifest.transferId()), "Surviving preparation not removed");
        }
        checkEmpty(spool, database);
    }

    private static void checkDiscardDuringExport(FileSpool spool, DatabaseManager database, byte[] data, Path directory)
            throws Exception {
        FileManifest manifest = prepare(spool, data);
        Path output = directory.resolve("discard-export.bin");
        var gate = new Gate(Phase.EXPORTING, false);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<Void> export = executor.submit(() -> {
                spool.export(manifest.transferId(), output, gate);
                return null;
            });
            Future<Boolean> discard;
            try {
                gate.awaitReached();
                var started = new CountDownLatch(1);
                discard = executor.submit(() -> {
                    started.countDown();
                    return spool.discard(manifest.transferId());
                });
                await(started);
                requirePending(discard, "Discard crossed active export");
            } finally {
                gate.release();
            }
            export.get(TIMEOUT, TimeUnit.SECONDS);
            assertTrue(discard.get(TIMEOUT, TimeUnit.SECONDS), "Discard did not remove exported file");
        }
        assertTrue(Arrays.equals(data, Files.readAllBytes(output)), "Export corrupted by discard");
        checkEmpty(spool, database);
    }

    private static void checkCleanupDuringCopy(FileSpool spool, DatabaseManager database, byte[] data)
            throws Exception {
        FileManifest original = prepare(spool, data);
        var gate = new Gate(Phase.ENCRYPTING, false);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<FileManifest> copy = executor.submit(() -> spool.copyOutgoing(original.transferId(), REMOTE, gate));
            Future<Integer> cleanup;
            try {
                gate.awaitReached();
                var started = new CountDownLatch(1);
                cleanup = executor.submit(() -> {
                    started.countDown();
                    return spool.discardInterruptedPreparations();
                });
                await(started);
                requirePending(cleanup, "Recovery cleanup crossed active preparation");
            } finally {
                gate.release();
            }
            FileManifest result = copy.get(TIMEOUT, TimeUnit.SECONDS);
            assertTrue(cleanup.get(TIMEOUT, TimeUnit.SECONDS) == 0, "Recovery removed live copy");
            assertTrue(result.sha256().equals(original.sha256()), "Copy changed digest");
            spool.verifyComplete(result.transferId());
            assertTrue(spool.discard(original.transferId()) && spool.discard(result.transferId()),
                    "Copy fixtures not removed");
        }
        checkEmpty(spool, database);
    }

    private static void checkCloseDuringExport(FileSpool spool, byte[] data, Path directory) throws Exception {
        FileManifest manifest = prepare(spool, data);
        Path output = directory.resolve("close-export.bin");
        var gate = new Gate(Phase.EXPORTING, false);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<Void> export = executor.submit(() -> {
                spool.export(manifest.transferId(), output, gate);
                return null;
            });
            Future<Void> close;
            try {
                gate.awaitReached();
                var started = new CountDownLatch(1);
                close = executor.submit(() -> {
                    started.countDown();
                    spool.close();
                    return null;
                });
                await(started);
                requirePending(close, "Close crossed active export");
            } finally {
                gate.release();
            }
            export.get(TIMEOUT, TimeUnit.SECONDS);
            close.get(TIMEOUT, TimeUnit.SECONDS);
        }
        assertTrue(Arrays.equals(data, Files.readAllBytes(output)), "Export corrupted by close");
        try {
            spool.copyFileKey(manifest.transferId());
            throw new AssertionError("Closed spool exposed key");
        } catch (IllegalStateException expected) {
        }
    }

    private static void checkEmpty(FileSpool spool, DatabaseManager database) throws Exception {
        var usage = spool.usage();
        assertTrue(usage.transfers() == 0 && usage.reservedBytes() == 0 && usage.storedBytes() == 0,
                "Spool accounting did not return to zero");
        try (var connection = database.getConnection();
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT COUNT(*) FROM file_spool_chunks")) {
            assertTrue(rows.next() && rows.getLong(1) == 0, "Orphan file chunks");
        }
    }

    private static void requirePending(Future<?> operation, String message) throws Exception {
        try {
            operation.get(100, TimeUnit.MILLISECONDS);
            throw new AssertionError(message);
        } catch (TimeoutException expected) {
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(TIMEOUT, TimeUnit.SECONDS), "Concurrency gate timed out");
    }
}
