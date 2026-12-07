package io.github.q7nm.sencentra;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;

import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.identity.IdentityManager;
import io.github.q7nm.sencentra.identity.IdentityStorage;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;

public final class VaultPasswordCheck {

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("sencentra-vault-password-");
        Path file = root.resolve("vault.bin"), identityFile = root.resolve("identity.bin");
        char[] oldPassword = "old-test-password".toCharArray(), newPassword = "new-test-password".toCharArray();
        byte[] historyKey = null;
        try (var vault = new VaultManager(file)) {
            vault.create(oldPassword);
            var identity = new IdentityManager(new IdentityStorage(vault, identityFile)).createIdentity();
            var offline = new OfflineEncryptionService(identity, vault);
            byte[] bundle = offline.publicBundle().encryptionKey();
            byte[] identityBytes = Files.readAllBytes(identityFile);
            require(ByteBuffer.wrap(identityBytes).getInt(4) == 1, "Identity format is not v1");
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
                reject(GeneralSecurityException.class,
                        () -> vault.changePassword("wrong-test-password".toCharArray(), newPassword));
                require(vault.isUnlocked() && Arrays.equals(before, Files.readAllBytes(file)),
                        "wrong password changed vault");
                require(Arrays.equals(bundle, offline.publicBundle().encryptionKey()),
                        "wrong password disabled offline key");
                reject(IllegalArgumentException.class, () -> vault.changePassword(oldPassword, "short".toCharArray()));
                require(vault.isUnlocked() && Arrays.equals(before, Files.readAllBytes(file)),
                        "weak password changed vault");

                Path foreignPath = root.resolve("foreign.bin");
                try (var foreign = new VaultManager(foreignPath)) {
                    foreign.create(oldPassword);
                }
                Files.copy(foreignPath, file, StandardCopyOption.REPLACE_EXISTING);
                byte[] foreignBytes = Files.readAllBytes(file);
                reject(GeneralSecurityException.class, () -> vault.changePassword(oldPassword, newPassword));
                require(vault.isUnlocked() && Arrays.equals(foreignBytes, Files.readAllBytes(file)),
                        "foreign master key replaced");
                require(Arrays.equals(bundle, offline.publicBundle().encryptionKey()),
                        "foreign vault replaced live key");
                Files.write(file, before);

                vault.changePassword(oldPassword, newPassword);
                require(vault.isUnlocked() && !Arrays.equals(before, Files.readAllBytes(file)), "vault not rewrapped");
                require(Arrays.equals(identityBytes, Files.readAllBytes(identityFile)), "identity file rewritten");
                require(Arrays.equals(bundle, offline.publicBundle().encryptionKey()), "offline key changed");
                require(Arrays.equals(plaintext, history.decrypt(encrypted, messageId, identity.nodeId(), peer)),
                        "live history lost");
                require(spool.snapshot(transfer).isPresent(), "live file lost");
                try (var reopened = new VaultManager(file)) {
                    reject(GeneralSecurityException.class, () -> reopened.unlock(oldPassword));
                    require(!reopened.isUnlocked(), "old password still unlocks");
                    reopened.unlock(newPassword);
                    byte[] derived = reopened.deriveKey("history");
                    try (var reopenedHistory = new HistoryEncryptionService(derived);
                            var reopenedSpool = FileSpool.open(database, identity.nodeId(), reopened)) {
                        require(Arrays.equals(historyKey, derived), "history key changed");
                        var loaded = new IdentityManager(new IdentityStorage(reopened, identityFile)).loadIdentity();
                        require(identity.nodeId().equals(loaded.nodeId()), "identity changed");
                        require(Arrays.equals(bundle,
                                new OfflineEncryptionService(loaded, reopened).publicBundle().encryptionKey()),
                                "offline key changed after restart");
                        require(Arrays.equals(plaintext,
                                reopenedHistory.decrypt(encrypted, messageId, identity.nodeId(), peer)),
                                "history lost after restart");
                        Path exported = root.resolve("exported.bin");
                        reopenedSpool.export(transfer, exported, FileWorkProgress.NONE);
                        require(Arrays.equals(plaintext, Files.readAllBytes(exported)),
                                "encrypted file lost after restart");
                    } finally {
                        Arrays.fill(derived, (byte) 0);
                    }
                }
            }
            try (var paths = Files.list(root)) {
                require(paths.noneMatch(path -> path.getFileName().toString().startsWith("vault-")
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
        System.out.println("Sencentra master password rewrap and encrypted data continuity checks passed");
    }

    private static void reject(Class<? extends Exception> expected, Action action) throws Exception {
        try {
            action.run();
        } catch (Exception error) {
            if (expected.isInstance(error))
                return;
            throw error;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }

    private static void require(boolean value, String reason) {
        if (!value)
            throw new AssertionError(reason);
    }

    @FunctionalInterface
    private interface Action {

        void run() throws Exception;
    }
}
