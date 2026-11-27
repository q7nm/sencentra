package io.github.q7nm.spark;

import io.github.q7nm.spark.identity.IdentityStorage;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.security.HistoryEncryptionService;
import io.github.q7nm.spark.security.VaultManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;

public final class VaultManagerCheck {

    private VaultManagerCheck() {
    }

    public static void main(String[] args) throws Exception {
        Path temporaryHome = Files.createTempDirectory("spark-vault-check-");

        try {
            char[] password = "spark-test-password".toCharArray();
            char[] wrongPassword = "incorrect-password".toCharArray();
            char[] replacementPassword = "new-spark-password".toCharArray();

            try (VaultManager vault = new VaultManager(
                    temporaryHome.resolve("vault.bin"))) {
                vault.create(password);

                byte[] identityKey = vault.deriveKey("identity");
                byte[] historyKey = vault.deriveKey("history");

                if (Arrays.equals(identityKey, historyKey)) {
                    throw new IllegalStateException("Vault purposes share a key");
                }

                KeyPair keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                String nodeId = HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256")
                                .digest(keyPair.getPublic().getEncoded()));

                IdentityStorage identityStorage = new IdentityStorage(
                        vault,
                        temporaryHome.resolve("identity.bin"));
                identityStorage.save(new NodeIdentity(nodeId, keyPair));

                HistoryEncryptionService history =
                        new HistoryEncryptionService(historyKey);

                byte[] text = "Persistent encrypted history".getBytes(StandardCharsets.UTF_8);
                byte[] encrypted = history.encrypt(
                        text,
                        "message-1",
                        nodeId,
                        "peer-id");

                byte[] decrypted = history.decrypt(
                        encrypted,
                        "message-1",
                        nodeId,
                        "peer-id");

                if (!Arrays.equals(text, decrypted)) {
                    throw new IllegalStateException("History encryption round trip failed");
                }

                history.close();
                Arrays.fill(text, (byte) 0);
                Arrays.fill(decrypted, (byte) 0);

                vault.lock();

                try {
                    vault.deriveKey("history");
                    throw new IllegalStateException("Locked vault returned a key");
                } catch (IllegalStateException expected) {
                    if (!"Vault is locked".equals(expected.getMessage())) {
                        throw expected;
                    }
                }

                try {
                    vault.unlock(wrongPassword);
                    throw new IllegalStateException("Wrong password was accepted");
                } catch (GeneralSecurityException expected) {
                    if (vault.isUnlocked()) {
                        throw new IllegalStateException("Vault remained unlocked after failure");
                    }
                }

                vault.unlock(password);

                byte[] restoredIdentityKey = vault.deriveKey("identity");
                if (!Arrays.equals(identityKey, restoredIdentityKey)) {
                    throw new IllegalStateException("Derived identity key changed");
                }

                NodeIdentity restoredIdentity = identityStorage.load();
                if (!nodeId.equals(restoredIdentity.nodeId())) {
                    throw new IllegalStateException("Identity did not survive restart");
                }

                vault.changePassword(password, replacementPassword);
                vault.lock();
                vault.unlock(replacementPassword);

                byte[] restoredHistoryKey = vault.deriveKey("history");
                if (!Arrays.equals(historyKey, restoredHistoryKey)) {
                    throw new IllegalStateException("History key changed after password change");
                }

                HistoryEncryptionService restoredHistory =
                        new HistoryEncryptionService(restoredHistoryKey);
                byte[] historyAfterRestart = restoredHistory.decrypt(
                        encrypted,
                        "message-1",
                        nodeId,
                        "peer-id");

                if (!"Persistent encrypted history".equals(
                        new String(historyAfterRestart, StandardCharsets.UTF_8))) {
                    throw new IllegalStateException("History could not be opened after password change");
                }

                restoredHistory.close();
                Arrays.fill(historyAfterRestart, (byte) 0);

                NodeIdentity identityAfterPasswordChange = identityStorage.load();
                if (!nodeId.equals(identityAfterPasswordChange.nodeId())) {
                    throw new IllegalStateException("Identity could not be opened after password change");
                }

                System.out.println("Vault create and unlock: passed");
                System.out.println("Independent purpose keys: passed");
                System.out.println("Wrong password rejection: passed");
                System.out.println("Identity encryption: passed");
                System.out.println("History encryption: passed");
                System.out.println("Password change without data re-encryption: passed");

                Arrays.fill(identityKey, (byte) 0);
                Arrays.fill(historyKey, (byte) 0);
                Arrays.fill(restoredIdentityKey, (byte) 0);
                Arrays.fill(restoredHistoryKey, (byte) 0);
                Arrays.fill(encrypted, (byte) 0);
                Arrays.fill(password, '\0');
                Arrays.fill(wrongPassword, '\0');
                Arrays.fill(replacementPassword, '\0');
            }

        } finally {
            try (var paths = Files.walk(temporaryHome)) {
                paths.sorted((left, right) -> right.compareTo(left))
                        .forEach(path -> {
                            try {
                                Files.deleteIfExists(path);
                            } catch (Exception ignored) {
                            }
                        });
            }
        }
    }
}
