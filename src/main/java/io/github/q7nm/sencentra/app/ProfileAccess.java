package io.github.q7nm.sencentra.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.q7nm.sencentra.backup.BackupRecoveryKeyFile;
import io.github.q7nm.sencentra.backup.BackupRestore;
import io.github.q7nm.sencentra.concurrent.ShutdownWait;
import io.github.q7nm.sencentra.config.AppPaths;
import io.github.q7nm.sencentra.config.ProfileLock;
import io.github.q7nm.sencentra.config.preferences.NetworkPreferences;
import io.github.q7nm.sencentra.identity.IdentityManager;
import io.github.q7nm.sencentra.identity.IdentityStorage;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

public final class ProfileAccess implements AutoCloseable {

    private static final Set<ProfileAccess> FAILED_SHUTDOWNS = ConcurrentHashMap.newKeySet();

    private final ProfileLock profileLock;
    private final Path directory;
    private final VaultManager vaultManager;
    private final IdentityStorage identityStorage;
    private final IdentityManager identityManager;

    private NodeRuntime runtime;
    private boolean closed;
    private boolean released;
    private Throwable shutdownFailure;

    private ProfileAccess(Path directory, ProfileLock profileLock) {
        this.directory = directory;
        this.profileLock = profileLock;
        Path keys = directory.resolve("keys");
        vaultManager = new VaultManager(keys.resolve("vault.bin"));
        identityStorage = new IdentityStorage(vaultManager, keys.resolve("identity.bin"));
        identityManager = new IdentityManager(identityStorage);
    }

    public static ProfileAccess open() throws IOException {
        return open(AppPaths.getDataDirectory());
    }

    static ProfileAccess open(Path directory) throws IOException {
        ProfileLock lock = ProfileLock.acquire(directory);
        try {
            lock.recoverInterruptedReplacement();
            if (Files.isDirectory(lock.profile()))
                AppPaths.initialize(lock.profile());
            return new ProfileAccess(lock.profile(), lock);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                lock.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void requireOpen() {
        if (closed)
            throw new IllegalStateException("Profile access is closed");
    }

    public boolean exists() {
        return vaultManager.exists();
    }

    public synchronized boolean needsCreation() throws IOException {
        requireOpen();
        AppPaths.initialize(directory);
        validateIdentityFiles();
        return !exists();
    }

    public synchronized NodeRuntime createRuntime(char[] password, char[] confirmation, boolean networkDefaults,
            Integer port, String bindHost, String advertisedHost) throws Exception {
        try {
            requireOpen();
            if (runtime != null)
                throw new IllegalStateException("Profile runtime already exists");
            try {
                AppPaths.initialize(directory);
                NodeIdentity identity;
                try {
                    identity = authenticateIdentity(password, confirmation);
                } finally {
                    clearPasswords(password, confirmation);
                }
                var network = networkPreferences(networkDefaults, port, bindHost, advertisedHost);
                runtime = new NodeRuntime(identity, network.port(), network.bindHost(), network.advertisedHost(),
                        vaultManager, directory);
                return runtime;
            } catch (Exception | LinkageError failure) {
                vaultManager.lock();
                throw failure;
            }
        } finally {
            clearPasswords(password, confirmation);
        }
    }

    private static void clearPasswords(char[] password, char[] confirmation) {
        if (password != null)
            Arrays.fill(password, '\0');
        if (confirmation != null)
            Arrays.fill(confirmation, '\0');
    }

    public synchronized void startRuntime() throws IOException {
        requireOpen();
        if (runtime == null)
            throw new IllegalStateException("Profile runtime not created");
        runtime.start();
    }

    public synchronized BackupRestore.Result restore(Path archive, char[] password, Path recovery, char[] newPassword,
            boolean replace) throws Exception {
        requireOpen();
        if (runtime != null || vaultManager.isUnlocked())
            throw new IllegalStateException("Profile is unlocked");
        byte[] key = null;
        try {
            if (recovery != null)
                key = BackupRecoveryKeyFile.read(recovery);
            return BackupRestore.restoreLocked(archive, profileLock, password, key, newPassword, replace);
        } finally {
            if (key != null)
                Arrays.fill(key, (byte) 0);
        }
    }

    public synchronized void retainAfterShutdownFailure(Throwable failure) {
        Objects.requireNonNull(failure);
        if (released)
            throw new IllegalStateException("Profile already released");
        closed = true;
        if (shutdownFailure == null)
            shutdownFailure = failure;
        FAILED_SHUTDOWNS.add(this);
    }

    public void closeRuntime() {
        ShutdownWait.requireExternalThread();
        synchronized (this) {
            closeRuntimeLocked();
        }
    }

    private void closeRuntimeLocked() {
        if (shutdownFailure != null)
            throw new IllegalStateException("Profile retained after failed shutdown", shutdownFailure);
        try {
            if (runtime != null)
                runtime.close();
            vaultManager.lock();
            runtime = null;
        } catch (RuntimeException | Error failure) {
            retainAfterShutdownFailure(failure);
            throw failure;
        }
    }

    @Override
    public void close() throws IOException {
        ShutdownWait.requireExternalThread();
        synchronized (this) {
            if (released)
                return;
            closed = true;
            closeRuntimeLocked();
            profileLock.close();
            released = true;
            FAILED_SHUTDOWNS.remove(this);
        }
    }

    private void validateIdentityFiles() throws IOException {
        if (vaultManager.exists() != identityStorage.exists()) {
            throw new IOException(
                    "Vault and identity files do not match. Preserve the profile and restore a valid backup.");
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

    private NetworkPreferences networkPreferences(boolean networkDefaults, Integer port, String bindHost,
            String advertisedHost) throws Exception {
        NetworkPreferences saved;
        if (networkDefaults)
            saved = NetworkPreferences.defaults();
        else {
            var database = new DatabaseManager(AppPaths.prepareDatabase(directory));
            database.initialize();
            saved = NetworkPreferences.load(new SettingsStorage(database));
        }
        return saved.override(port, bindHost, advertisedHost);
    }
}
