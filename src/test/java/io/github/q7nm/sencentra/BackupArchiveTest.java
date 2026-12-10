package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.backup.BackupArchive;
import io.github.q7nm.sencentra.security.vault.VaultManager;

@Tag("component")
@Tag("backup")
@Timeout(180)
final class BackupArchiveTest {

    private static void rejected(@NonNull Executable action) {
        var failure = assertThrows(Exception.class, action);
        assertTrue(failure instanceof IOException || failure instanceof GeneralSecurityException,
                () -> "Unexpected rejection: " + failure);
    }

    @Test
    void reportsUnsupportedPublicationAndRemovesTheTemporaryArchive(@TempDir Path dir) throws Exception {
        var payload = Files.writeString(dir.resolve("payload"), "contents");
        try (var vault = new VaultManager(dir.resolve("vault.bin"));
                var zip = FileSystems.newFileSystem(dir.resolve("filesystem.zip"), Map.of("create", "true"))) {
            vault.create("disposable-password".toCharArray());
            var destination = zip.getPath("/backup");
            var failure = assertThrows(IOException.class, () -> BackupArchive.write(payload, destination, vault, null));
            assertTrue(failure.getMessage().contains("destination must allow hard links"));
            assertInstanceOf(UnsupportedOperationException.class, failure.getCause());
            try (var files = Files.list(destination.getParent())) {
                assertEquals(0, files.count());
            }
        }
    }

    @Test
    void publishesOnlyOneCompleteArchiveWhenWritersCompete(@TempDir Path dir) throws Exception {
        var first = Files.writeString(dir.resolve("first"), "first payload");
        var second = Files.writeString(dir.resolve("second"), "second payload");
        var destination = dir.resolve("backup");
        try (var vault = new VaultManager(dir.resolve("vault.bin"));
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            vault.create("disposable-password".toCharArray());
            var start = new CyclicBarrier(2);
            var left = workers.submit(() -> tryPublish(start, first, destination, vault));
            var right = workers.submit(() -> tryPublish(start, second, destination, vault));
            boolean firstWon = Boolean.TRUE.equals(left.get(15, TimeUnit.SECONDS));
            assertEquals(!firstWon, right.get(15, TimeUnit.SECONDS));
            var staging = dir.resolve("restored");
            BackupArchive.restore(destination, staging, "disposable-password".toCharArray());
            assertEquals(Files.readString(firstWon ? first : second), Files.readString(staging.resolve("payload.bin")));
            try (var files = Files.list(dir)) {
                assertFalse(files.anyMatch(path -> path.getFileName().toString().startsWith(".sencentra-backup-")));
            }
        }
    }

    private static boolean tryPublish(CyclicBarrier start, Path payload, Path destination, VaultManager vault)
            throws Exception {
        start.await(5, TimeUnit.SECONDS);
        try {
            BackupArchive.write(payload, destination, vault, null);
            return true;
        } catch (FileAlreadyExistsException exists) {
            return false;
        }
    }

    @Test
    void cleansTheTemporaryArchiveWhenWritingIsInterrupted(@TempDir Path dir) throws Exception {
        var payload = Files.writeString(dir.resolve("payload"), "contents");
        var destination = dir.resolve("backup");
        try (var vault = new VaultManager(dir.resolve("vault.bin"))) {
            vault.create("disposable-password".toCharArray());
            Thread.currentThread().interrupt();
            try {
                assertThrows(InterruptedIOException.class,
                        () -> BackupArchive.write(payload, destination, vault, null));
            } finally {
                Thread.interrupted();
            }
            assertFalse(Files.exists(destination));
            try (var files = Files.list(dir)) {
                assertFalse(files.anyMatch(path -> path.getFileName().toString().startsWith(".sencentra-backup-")));
            }
        }
    }

    @Test
    void authenticatesArchiveAndRecoveryKey(@TempDir Path dir) throws Exception {
        char[] original = "original-password".toCharArray();
        char[] changed = "changed-password".toCharArray();
        char[] recovered = "recovered-password".toCharArray();
        byte[] recovery = BackupArchive.generateRecoveryKey();
        byte[] wrong = BackupArchive.generateRecoveryKey();
        try (var vault = new VaultManager(dir.resolve("source").resolve("vault.bin"))) {
            vault.create(original);
            byte[] expected = vault.deriveKey("history");
            byte[] data = new byte[2 * 1024 * 1024 + 19];
            new Random(73).nextBytes(data);
            Path payload = Files.write(dir.resolve("input"), data);
            Path archive = dir.resolve("copy.sencentrabackup");
            BackupArchive.write(payload, archive, vault, recovery);
            byte[] encoded = Files.readAllBytes(archive);
            rejected(() -> BackupArchive.write(payload, archive, vault, recovery));
            assertTrue(Arrays.equals(encoded, Files.readAllBytes(archive)), "Archive overwritten");
            vault.changePassword(original, changed);
            Path restored = dir.resolve("password");
            BackupArchive.restore(archive, restored, original);
            verify(restored, original, expected, data);
            rejected(() -> BackupArchive.restore(archive, restored, original));
            verify(restored, original, expected, data);
            Path failure = dir.resolve("failure");
            rejected(() -> BackupArchive.restore(archive, failure, changed));
            assertTrue(!Files.exists(failure), "Wrong password left staging");
            rejected(() -> BackupArchive.restoreWithRecovery(archive, failure, wrong, recovered));
            assertTrue(!Files.exists(failure), "Wrong recovery key left staging");
            Path byRecovery = dir.resolve("recovery");
            BackupArchive.restoreWithRecovery(archive, byRecovery, recovery, recovered);
            verify(byRecovery, recovered, expected, data);
            try (var restoredVault = new VaultManager(byRecovery.resolve("vault.bin"))) {
                rejected(() -> restoredVault.unlock(original));
            }
            for (int position : new int[] { 0, 8, 24, 40, 145, 210, encoded.length - 1 }) {
                byte[] damaged = encoded.clone();
                damaged[position] ^= 1;
                Path broken = Files.write(dir.resolve("broken"), damaged);
                rejected(() -> BackupArchive.restore(broken, failure, original));
                assertTrue(!Files.exists(failure), "Tampered archive left staging");
            }
            for (int length : new int[] { 20, encoded.length - 1, encoded.length + 1 }) {
                Path broken = Files.write(dir.resolve("broken"), Arrays.copyOf(encoded, length));
                rejected(() -> BackupArchive.restore(broken, failure, original));
                assertTrue(!Files.exists(failure), "Invalid length left staging");
            }
            Path empty = Files.write(dir.resolve("empty"), new byte[0]);
            Path emptyArchive = dir.resolve("empty.sencentrabackup");
            BackupArchive.write(empty, emptyArchive, vault, null);
            Path emptyRestore = dir.resolve("empty-restored");
            BackupArchive.restore(emptyArchive, emptyRestore, changed);
            verify(emptyRestore, changed, expected, new byte[0]);
            rejected(() -> BackupArchive.restoreWithRecovery(emptyArchive, failure, recovery, recovered));
            assertTrue(!Files.exists(failure), "Missing recovery left staging");
            byte[] emptyDamaged = Files.readAllBytes(emptyArchive);
            emptyDamaged[emptyDamaged.length - 1] ^= 1;
            Path broken = Files.write(dir.resolve("broken"), emptyDamaged);
            rejected(() -> BackupArchive.restore(broken, failure, changed));
            assertTrue(!Files.exists(failure), "Empty payload not authenticated");
            assertTrue(Arrays.equals(expected, vault.deriveKey("history")), "Live key changed");
            assertTrue(Arrays.equals(data, Files.readAllBytes(payload)), "Source payload changed");
            Arrays.fill(expected, (byte) 0);
        } finally {
            Arrays.fill(original, '\0');
            Arrays.fill(changed, '\0');
            Arrays.fill(recovered, '\0');
            Arrays.fill(recovery, (byte) 0);
            Arrays.fill(wrong, (byte) 0);
            try (var paths = Files.walk(dir)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
    }

    private static void verify(Path staging, char[] password, byte[] key, byte[] data) throws Exception {
        try (var vault = new VaultManager(staging.resolve("vault.bin"))) {
            vault.unlock(password);
            assertTrue(Arrays.equals(key, vault.deriveKey("history")), "Master key differs");
        }
        assertTrue(Arrays.equals(data, Files.readAllBytes(staging.resolve("payload.bin"))), "Payload differs");
    }
}
