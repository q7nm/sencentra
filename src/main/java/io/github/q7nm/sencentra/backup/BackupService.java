package io.github.q7nm.sencentra.backup;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import io.github.q7nm.sencentra.concurrent.ShutdownWait;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

public final class BackupService implements AutoCloseable {

    private static final String POLICY_SETTING = "backup_policy";
    private static final String STATUS_SETTING = "backup_status";
    private static final long RETRY_MILLIS = TimeUnit.MINUTES.toMillis(5);
    private static final Pattern NAME = Pattern
            .compile("auto-([0-9]{19}-[0-9a-f]{32})-([0-9a-f]{32})\\.sencentrabackup");

    public enum Error {

        NONE, CONFIG_INVALID, COPY_FAILED, ROTATION_FAILED, STATE_FAILED
    }

    public record Status(boolean running, long lastSuccessMillis, Error error) {
    }

    private final DatabaseManager database;
    private final SettingsStorage settings;
    private final Path identityFile;
    private final Path profile;
    private final String nodeId;
    private final VaultManager vault;
    private final LongSupplier clock;
    private final ScheduledExecutorService worker = Executors
            .newSingleThreadScheduledExecutor(task -> ShutdownWait.newWorker(task, "sencentra-backup"));

    private volatile BackupPolicy policy = BackupPolicy.defaults();
    private volatile Status status = new Status(false, 0, Error.NONE);
    private byte[] sealedRecovery;
    private long failedAttempt = -1;
    private boolean forceDue;
    private volatile boolean closed;
    private boolean started;

    private final Object submissionLock = new Object();
    private CompletableFuture<?> pendingOperation;
    private Runnable pendingCleanup;

    public BackupService(DatabaseManager database, Path identityFile, Path profile, String nodeId, VaultManager vault)
            throws SQLException {
        this(database, identityFile, profile, nodeId, vault, System::currentTimeMillis);
    }

    BackupService(DatabaseManager database, Path identityFile, Path profile, String nodeId, VaultManager vault,
            LongSupplier clock) throws SQLException {
        this.database = Objects.requireNonNull(database);
        this.settings = new SettingsStorage(database);
        this.identityFile = identityFile.toAbsolutePath().normalize();
        this.profile = profile.toAbsolutePath().normalize();
        if (nodeId == null || !NodeIdentity.isCanonicalId(nodeId))
            throw new IllegalArgumentException("Invalid backup node ID");
        this.nodeId = nodeId;
        this.vault = Objects.requireNonNull(vault);
        this.clock = Objects.requireNonNull(clock);
        try {
            var storedStatus = settings.findSetting(STATUS_SETTING);
            if (storedStatus.isPresent()) {
                String[] parts = storedStatus.get().split("\\|", -1);
                if (parts.length != 2)
                    throw new IllegalArgumentException("Invalid backup status");
                long last = Long.parseLong(parts[0]);
                if (last < 0)
                    throw new IllegalArgumentException("Invalid backup time");
                status = new Status(false, last, Error.valueOf(parts[1]));
            }
            var stored = settings.findSetting(POLICY_SETTING);
            if (stored.isPresent())
                loadPolicy(stored.get());
        } catch (IllegalArgumentException e) {
            policy = BackupPolicy.defaults();
            sealedRecovery = null;
            status = new Status(false, status.lastSuccessMillis(), Error.CONFIG_INVALID);
        }
    }

    public BackupPolicy policy() {
        return policy;
    }

    public record Usage(long files, long bytes, boolean available) {
    }

    public synchronized Usage usage() throws GeneralSecurityException, IOException {
        Path parent = policy.directory();
        if (parent == null)
            return new Usage(0, 0, true);
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS))
            return new Usage(0, 0, false);
        Path directory = validateDirectory(parent).resolve("sencentra-auto-" + nodeId);
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS))
            return new Usage(0, 0, true);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            return new Usage(0, 0, false);
        validateDirectory(directory);
        long count = 0, bytes = 0, scanned = 0;
        try (var entries = Files.newDirectoryStream(directory)) {
            for (Path path : entries) {
                if (++scanned > 8192)
                    throw new IOException("Backup usage scan limit exceeded");
                if (Thread.currentThread().isInterrupted())
                    throw new IOException("Backup usage interrupted");
                if (owned(path)) {
                    count++;
                    bytes = Math.addExact(bytes, Files.size(path));
                }
            }
        }
        return new Usage(count, bytes, true);
    }

    public Status status() {
        return status;
    }

    public boolean operationPending() {
        synchronized (submissionLock) {
            return pendingOperation != null;
        }
    }

    public CompletionStage<Void> configureAsync(BackupPolicy requested, byte[] recoveryKey) {
        byte[] copy = recoveryKey == null ? null : recoveryKey.clone();
        return submit(() -> {
            configure(requested, copy);
            return null;
        }, () -> wipe(copy));
    }

    public CompletionStage<Path> createManual(Path destination, BackupSelection selection,
            boolean useConfiguredRecovery, byte[] recoveryKey) {
        Objects.requireNonNull(destination);
        Objects.requireNonNull(selection);
        if (useConfiguredRecovery && recoveryKey != null)
            throw new IllegalArgumentException("Choose configured or explicit recovery key");
        if (recoveryKey != null && recoveryKey.length != 32)
            throw new IllegalArgumentException("Invalid recovery key");
        byte[] copy = recoveryKey == null ? null : recoveryKey.clone();
        return submit(() -> manualCopy(destination, selection, useConfiguredRecovery, copy), () -> wipe(copy));
    }

    private synchronized Path manualCopy(Path destination, BackupSelection selection, boolean useConfiguredRecovery,
            byte[] explicit) throws IOException, SQLException, GeneralSecurityException {
        ensureOpen();
        Path absolute = destination.toAbsolutePath().normalize();
        if (absolute.getParent() == null)
            throw new IOException("Invalid backup path");
        Path target = validateDirectory(absolute.getParent()).resolve(absolute.getFileName());
        if (!target.getFileName().toString().endsWith(".sencentrabackup"))
            throw new IOException("Backup filename must end with .sencentrabackup");
        byte[] recovered = null;
        try {
            if (useConfiguredRecovery && sealedRecovery != null)
                recovered = seal(sealedRecovery, false);
            BackupSnapshot.create(database, identityFile, vault, selection, profile, target,
                    useConfiguredRecovery ? recovered : explicit);
            return target;
        } finally {
            wipe(recovered);
        }
    }

    private <T> CompletionStage<T> submit(Callable<T> action, Runnable cleanup) {
        var result = new CompletableFuture<T>();
        synchronized (submissionLock) {
            if (closed || pendingOperation != null) {
                cleanup.run();
                result.completeExceptionally(new IllegalStateException(
                        closed ? "Backup service is closed" : "Another backup operation is pending"));
                return result.minimalCompletionStage();
            }
            pendingOperation = result;
            pendingCleanup = cleanup;
            try {
                worker.execute(() -> {
                    Runnable complete;
                    try {
                        T value = action.call();
                        complete = () -> result.complete(value);
                    } catch (Throwable e) {
                        complete = () -> result.completeExceptionally(e);
                    } finally {
                        synchronized (submissionLock) {
                            cleanup.run();
                            pendingOperation = null;
                            pendingCleanup = null;
                        }
                    }
                    complete.run();
                });
            } catch (RejectedExecutionException e) {
                cleanup.run();
                pendingOperation = null;
                pendingCleanup = null;
                result.completeExceptionally(e);
            }
        }
        return result.minimalCompletionStage();
    }

    private static void wipe(byte[] bytes) {
        if (bytes != null)
            Arrays.fill(bytes, (byte) 0);
    }

    public synchronized void start() {
        ensureOpen();
        if (started)
            return;
        started = true;
        worker.scheduleWithFixedDelay(this::runDue, 0, 1, TimeUnit.MINUTES);
    }

    public synchronized void configure(BackupPolicy requested, byte[] recoveryKey)
            throws IOException, SQLException, GeneralSecurityException {
        ensureOpen();
        Objects.requireNonNull(requested);
        Path directory = requested.directory();
        if (requested.enabled())
            directory = validateDirectory(directory);
        BackupPolicy next = new BackupPolicy(requested.enabled(), directory, requested.intervalHours(),
                requested.retention(), requested.selection(), requested.recoveryEnabled());
        byte[] replacement = null;
        if (next.recoveryEnabled()) {
            if (recoveryKey != null) {
                if (recoveryKey.length != 32)
                    throw new IllegalArgumentException("Invalid recovery key");
                replacement = seal(recoveryKey, true);
            } else {
                if (sealedRecovery == null)
                    throw new IllegalArgumentException("Recovery key required");
                replacement = sealedRecovery.clone();
            }
        } else if (recoveryKey != null) {
            throw new IllegalArgumentException("Recovery key not enabled");
        }
        try {
            settings.saveSetting(POLICY_SETTING, encodePolicy(next, replacement));
        } catch (SQLException | RuntimeException e) {
            if (replacement != null)
                Arrays.fill(replacement, (byte) 0);
            throw e;
        }
        if (sealedRecovery != null)
            Arrays.fill(sealedRecovery, (byte) 0);
        sealedRecovery = replacement;
        forceDue = next.enabled() && (!policy.equals(next) || recoveryKey != null);
        policy = next;
        failedAttempt = -1;
        saveStatus(status.lastSuccessMillis(), Error.NONE);
    }

    private Path validateDirectory(Path directory) throws IOException {
        if (directory == null || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Backup directory must exist and must not be a symbolic link");
        Path real = directory.toRealPath();
        Path live = profile.toRealPath();
        Path previous = live.resolveSibling("." + live.getFileName() + ".restore-previous");
        if (real.startsWith(live) || real.startsWith(previous))
            throw new IOException("Backup directory must be outside the live and retained profiles");
        return real;
    }

    synchronized void runDue() {
        if (closed || !policy.enabled())
            return;
        long now = Math.max(0, clock.getAsLong());
        long last = status.lastSuccessMillis();
        if (failedAttempt >= 0 && now >= failedAttempt && now - failedAttempt < RETRY_MILLIS)
            return;
        if (!forceDue && last > 0 && now >= last && now - last < TimeUnit.HOURS.toMillis(policy.intervalHours()))
            return;
        status = new Status(true, last, Error.NONE);
        Path directory;
        Path destination;
        byte[] recovery = null;
        try {
            directory = autoDirectory();
            destination = directory.resolve(newName(now));
            if (sealedRecovery != null)
                recovery = seal(sealedRecovery, false);
            BackupSnapshot.create(database, identityFile, vault, policy.selection(), profile, destination, recovery);
        } catch (IOException | SQLException | GeneralSecurityException | RuntimeException e) {
            failedAttempt = now;
            forceDue = true;
            saveStatus(last, Error.COPY_FAILED);
            return;
        } finally {
            if (recovery != null)
                Arrays.fill(recovery, (byte) 0);
        }
        long completed = Math.max(1, clock.getAsLong());
        failedAttempt = -1;
        forceDue = false;
        if (!saveStatus(completed, Error.NONE))
            return;
        try {
            rotate(directory, destination);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            saveStatus(completed, Error.ROTATION_FAILED);
        }
    }

    private boolean saveStatus(long last, Error error) {
        try {
            settings.saveSetting(STATUS_SETTING, last + "|" + error.name());
            status = new Status(false, last, error);
            return true;
        } catch (SQLException | RuntimeException e) {
            status = new Status(false, last, Error.STATE_FAILED);
            return false;
        }
    }

    private Path autoDirectory() throws IOException {
        Path parent = validateDirectory(policy.directory());
        Path directory = parent.resolve("sencentra-auto-" + nodeId);
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.getFileStore(parent).supportsFileAttributeView("posix"))
                Files.createDirectory(directory,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            else
                Files.createDirectory(directory);
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid automatic backup directory");
        return validateDirectory(directory);
    }

    private String newName(long now) throws GeneralSecurityException {
        String body = String.format(Locale.ROOT, "%019d-%s", now, UUID.randomUUID().toString().replace("-", ""));
        return "auto-" + body + "-" + tag(body) + ".sencentrabackup";
    }

    private String tag(String body) throws GeneralSecurityException {
        byte[] key = vault.deriveKey("backup-rotation-v1");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(Arrays.copyOf(mac.doFinal(body.getBytes(StandardCharsets.US_ASCII)), 16));
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private boolean owned(Path path) throws GeneralSecurityException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            return false;
        var match = NAME.matcher(path.getFileName().toString());
        return match.matches() && tag(match.group(1)).equals(match.group(2));
    }

    private void rotate(Path directory, Path current) throws IOException, GeneralSecurityException {
        var older = new ArrayList<Path>();
        try (var entries = Files.newDirectoryStream(directory, "auto-*.sencentrabackup")) {
            for (Path path : entries) {
                if (path.equals(current) || !owned(path))
                    continue;
                if (older.size() >= 4096)
                    throw new IOException("Too many automatic backup versions");
                older.add(path);
            }
        }
        older.sort(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed());
        for (int i = policy.retention() - 1; i < older.size(); i++) {
            if (Thread.currentThread().isInterrupted())
                throw new IOException("Backup rotation interrupted");
            Path path = older.get(i);
            if (owned(path))
                Files.deleteIfExists(path);
        }
    }

    private byte[] seal(byte[] value, boolean encrypt) throws GeneralSecurityException, IOException {
        byte[] key = vault.deriveKey("backup-auto-recovery-v1");
        try (var crypto = new HistoryEncryptionService(key)) {
            return encrypt ? crypto.encrypt(value, "backup-auto-recovery-v1", nodeId, nodeId)
                    : crypto.decrypt(value, "backup-auto-recovery-v1", nodeId, nodeId);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private static String encodePolicy(BackupPolicy policy, byte[] sealed) {
        var selection = policy.selection();
        int flags = (selection.contacts() ? 1 : 0) | (selection.settings() ? 2 : 0) | (selection.profile() ? 4 : 0)
                | (selection.directory() ? 8 : 0) | (selection.history() ? 16 : 0) | (selection.attachments() ? 32 : 0);
        var base64 = Base64.getUrlEncoder().withoutPadding();
        return String.join("|", "1", policy.enabled() ? "1" : "0",
                policy.directory() == null ? ""
                        : base64.encodeToString(policy.directory().toString().getBytes(StandardCharsets.UTF_8)),
                Integer.toString(policy.intervalHours()), Integer.toString(policy.retention()), Integer.toString(flags),
                sealed == null ? "" : base64.encodeToString(sealed));
    }

    private void loadPolicy(String value) {
        if (value.length() > 32768)
            throw new IllegalArgumentException("Backup policy too large");
        String[] parts = value.split("\\|", -1);
        if (parts.length != 7 || !"1".equals(parts[0]) || !("1".equals(parts[1]) || "0".equals(parts[1])))
            throw new IllegalArgumentException("Invalid backup policy");
        var decoder = Base64.getUrlDecoder();
        Path directory = parts[2].isEmpty() ? null
                : Path.of(new String(decoder.decode(parts[2]), StandardCharsets.UTF_8));
        int flags = Integer.parseInt(parts[5]);
        if (flags < 0 || flags > 63)
            throw new IllegalArgumentException("Invalid backup categories");
        var selection = new BackupSelection((flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0, (flags & 8) != 0,
                (flags & 16) != 0, (flags & 32) != 0);
        byte[] sealed = parts[6].isEmpty() ? null : decoder.decode(parts[6]);
        if (sealed != null && sealed.length != 61)
            throw new IllegalArgumentException("Invalid recovery envelope");
        policy = new BackupPolicy("1".equals(parts[1]), directory, Integer.parseInt(parts[3]),
                Integer.parseInt(parts[4]), selection, sealed != null);
        sealedRecovery = sealed;
    }

    private void ensureOpen() {
        if (closed)
            throw new IllegalStateException("Backup service is closed");
    }

    @Override
    public void close() {
        ShutdownWait.requireExternalThread();
        synchronized (submissionLock) {
            closed = true;
            worker.shutdownNow();
        }
        boolean interrupted = false;
        while (!worker.isTerminated()) {
            try {
                worker.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        CompletableFuture<?> abandoned;
        synchronized (submissionLock) {
            abandoned = pendingOperation;
            if (pendingCleanup != null)
                pendingCleanup.run();
            pendingOperation = null;
            pendingCleanup = null;
        }
        if (abandoned != null)
            abandoned.completeExceptionally(new CancellationException("Backup service closed"));
        synchronized (this) {
            if (sealedRecovery != null)
                Arrays.fill(sealedRecovery, (byte) 0);
            sealedRecovery = null;
        }
        if (interrupted)
            Thread.currentThread().interrupt();
    }
}
