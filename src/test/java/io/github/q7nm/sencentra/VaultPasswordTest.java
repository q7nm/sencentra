package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.identity.IdentityManager;
import io.github.q7nm.sencentra.identity.IdentityStorage;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;

@Tag("component")
@Tag("vault")
@Timeout(180)
final class VaultPasswordTest {

    @Test
    void rewrapsKeysWithoutLosingData(@TempDir Path root) throws Exception {
        Path file = root.resolve("vault.bin"), identityFile = root.resolve("identity.bin");
        char[] oldPassword = "old-test-password".toCharArray(), newPassword = "new-test-password".toCharArray();
        byte[] historyKey = null;
        try (var vault = new VaultManager(file)) {
            vault.create(oldPassword);
            var identity = new IdentityManager(new IdentityStorage(vault, identityFile)).createIdentity();
            var offline = new OfflineEncryptionService(identity, vault);
            byte[] bundle = offline.publicBundle().encryptionKey();
            byte[] identityBytes = Files.readAllBytes(identityFile);
            assertTrue(ByteBuffer.wrap(identityBytes).getInt(4) == 1, "Identity format is not v1");
            byte[] before = Files.readAllBytes(file);
            historyKey = vault.deriveKey("history");
            byte[] plaintext = new byte[] { 1, 2, 3, 4 };
            String messageId = UUID.randomUUID().toString(), peer = "b".repeat(64);
            var database = new DatabaseManager(root.resolve("sencentra.db"));
            database.initialize();
            Path source = root.resolve("original.bin");
            Files.write(source, plaintext);
            String transfer;
            try (var history = new HistoryEncryptionService(historyKey);
                    var spool = FileSpool.open(database, identity.nodeId(), vault)) {
                byte[] encrypted = history.encrypt(plaintext, messageId, identity.nodeId(), peer);
                transfer = spool.prepareOutgoing(source, peer, "application/octet-stream", FileWorkProgress.NONE)
                        .transferId();
                assertThrows(GeneralSecurityException.class,
                        () -> vault.changePassword("wrong-test-password".toCharArray(), newPassword));
                assertTrue(vault.isUnlocked() && Arrays.equals(before, Files.readAllBytes(file)),
                        "wrong password changed vault");
                assertTrue(Arrays.equals(bundle, offline.publicBundle().encryptionKey()),
                        "wrong password disabled offline key");
                assertThrows(IllegalArgumentException.class,
                        () -> vault.changePassword(oldPassword, "short".toCharArray()));
                assertTrue(vault.isUnlocked() && Arrays.equals(before, Files.readAllBytes(file)),
                        "weak password changed vault");

                Path foreignPath = root.resolve("foreign.bin");
                try (var foreign = new VaultManager(foreignPath)) {
                    foreign.create(oldPassword);
                }
                Files.copy(foreignPath, file, StandardCopyOption.REPLACE_EXISTING);
                byte[] foreignBytes = Files.readAllBytes(file);
                assertThrows(GeneralSecurityException.class, () -> vault.changePassword(oldPassword, newPassword));
                assertTrue(vault.isUnlocked() && Arrays.equals(foreignBytes, Files.readAllBytes(file)),
                        "foreign master key replaced");
                assertTrue(Arrays.equals(bundle, offline.publicBundle().encryptionKey()),
                        "foreign vault replaced live key");
                Files.write(file, before);

                vault.changePassword(oldPassword, newPassword);
                assertTrue(vault.isUnlocked() && !Arrays.equals(before, Files.readAllBytes(file)),
                        "vault not rewrapped");
                assertTrue(Arrays.equals(identityBytes, Files.readAllBytes(identityFile)), "identity file rewritten");
                assertTrue(Arrays.equals(bundle, offline.publicBundle().encryptionKey()), "offline key changed");
                assertTrue(Arrays.equals(plaintext, history.decrypt(encrypted, messageId, identity.nodeId(), peer)),
                        "live history lost");
                assertTrue(spool.snapshot(transfer).isPresent(), "live file lost");
                try (var reopened = new VaultManager(file)) {
                    assertThrows(GeneralSecurityException.class, () -> reopened.unlock(oldPassword));
                    assertTrue(!reopened.isUnlocked(), "old password still unlocks");
                    reopened.unlock(newPassword);
                    byte[] derived = reopened.deriveKey("history");
                    try (var reopenedHistory = new HistoryEncryptionService(derived);
                            var reopenedSpool = FileSpool.open(database, identity.nodeId(), reopened)) {
                        assertTrue(Arrays.equals(historyKey, derived), "history key changed");
                        var loaded = new IdentityManager(new IdentityStorage(reopened, identityFile)).loadIdentity();
                        assertTrue(identity.nodeId().equals(loaded.nodeId()), "identity changed");
                        assertTrue(
                                Arrays.equals(bundle,
                                        new OfflineEncryptionService(loaded, reopened).publicBundle().encryptionKey()),
                                "offline key changed after restart");
                        assertTrue(
                                Arrays.equals(plaintext,
                                        reopenedHistory.decrypt(encrypted, messageId, identity.nodeId(), peer)),
                                "history lost after restart");
                        Path exported = root.resolve("exported.bin");
                        reopenedSpool.export(transfer, exported, FileWorkProgress.NONE);
                        assertTrue(Arrays.equals(plaintext, Files.readAllBytes(exported)),
                                "encrypted file lost after restart");
                    } finally {
                        Arrays.fill(derived, (byte) 0);
                    }
                }
            }
            try (var paths = Files.list(root)) {
                assertTrue(paths.noneMatch(path -> path.getFileName().toString().startsWith("vault-")
                        && path.getFileName().toString().endsWith(".tmp")), "temporary vault retained");
            }
        } finally {
            Arrays.fill(oldPassword, '\0');
            Arrays.fill(newPassword, '\0');
            if (historyKey != null)
                Arrays.fill(historyKey, (byte) 0);
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
    }
}
