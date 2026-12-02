package io.github.q7nm.spark.app;

import io.github.q7nm.spark.backup.BackupRecoveryKeyFile;
import io.github.q7nm.spark.backup.BackupRestore;
import io.github.q7nm.spark.config.NetworkPreferences;
import io.github.q7nm.spark.config.ProfileLock;
import io.github.q7nm.spark.identity.IdentityManager;
import io.github.q7nm.spark.identity.IdentityStorage;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.security.vault.VaultManager;
import io.github.q7nm.spark.storage.DatabaseManager;
import io.github.q7nm.spark.storage.SettingsStorage;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;

public final class ProfileAccess implements AutoCloseable {
    private final ProfileLock profileLock;
    private final VaultManager vaultManager = new VaultManager();
    private final IdentityStorage identityStorage = new IdentityStorage(vaultManager);
    private final IdentityManager identityManager = new IdentityManager(identityStorage);

    public ProfileAccess(ProfileLock profileLock) {
        this.profileLock = Objects.requireNonNull(profileLock);
    }

    public boolean exists() {
        return vaultManager.exists();
    }

    public boolean needsCreation() throws IOException {
        validateIdentityFiles();
        return !exists();
    }

    public NodeRuntime createRuntime(char[] password, char[] confirmation,
            boolean networkDefaults, Integer port, String bindHost, String advertisedHost) throws Exception {
        NodeIdentity identity;
        try {
            identity = authenticateIdentity(password, confirmation);
        } finally {
            if (password != null) Arrays.fill(password, '\0');
            if (confirmation != null) Arrays.fill(confirmation, '\0');
        }
        var network = networkPreferences(networkDefaults, port, bindHost, advertisedHost);
        return new NodeRuntime(identity, network.port(), network.bindHost(),
                network.advertisedHost(), vaultManager);
    }

    public BackupRestore.Result restore(Path archive, char[] password, Path recovery,
            char[] newPassword, boolean replace) throws Exception {
        if (vaultManager.isUnlocked()) throw new IllegalStateException("Profile is unlocked");
        byte[] key = null;
        try {
            if (recovery != null) key = BackupRecoveryKeyFile.read(recovery);
            return BackupRestore.restoreLocked(archive, profileLock, password, key, newPassword, replace);
        } finally {
            if (key != null) Arrays.fill(key, (byte)0);
        }
    }

    public void lock() {
        vaultManager.lock();
    }

    @Override
    public void close() {
        vaultManager.close();
    }

    private void validateIdentityFiles() throws IOException {
        if (vaultManager.exists() != identityStorage.exists()) {
            throw new IOException("Vault and identity files do not match. Preserve the profile and restore a valid backup.");
        }
    }

    private NodeIdentity authenticateIdentity(char[] password, char[] confirmation) throws Exception {
        validateIdentityFiles();
        if (vaultManager.exists()) {
            vaultManager.unlock(password);
            return identityManager.loadIdentity();
        }
        if (!Arrays.equals(password, confirmation)) {
            throw new IllegalArgumentException("Passwords do not match");
        }
        vaultManager.create(password);
        try {
            return identityManager.createIdentity();
        } catch (Exception exception) {
            vaultManager.deleteVault();
            throw exception;
        }
    }

    private static NetworkPreferences networkPreferences(boolean networkDefaults,
            Integer port, String bindHost, String advertisedHost) throws Exception {
        NetworkPreferences saved;
        if (networkDefaults) saved = NetworkPreferences.defaults();
        else {
            var database = new DatabaseManager();
            database.initialize();
            saved = NetworkPreferences.load(new SettingsStorage(database));
        }
        return saved.override(port, bindHost, advertisedHost);
    }
}
