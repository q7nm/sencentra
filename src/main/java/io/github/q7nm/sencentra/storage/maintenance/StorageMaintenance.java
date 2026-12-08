package io.github.q7nm.sencentra.storage.maintenance;

import io.github.q7nm.sencentra.storage.DatabaseManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

import io.github.q7nm.sencentra.backup.BackupService;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.storage.FileStoragePolicy;

public final class StorageMaintenance {

    public record Report(long databaseBytes, long sidecarBytes, long profileOtherBytes, long freeDiskBytes,
            long reusableDatabaseBytes, long historyPayloadBytes, long localStoredBytes, long localReservedBytes,
            long relayMessageBytes, long relayFileBytes, long relayReservedBytes, long localQuotaBytes,
            long localTransfers, long relayReservations, BackupService.Usage automaticBackups) {
    }

    public record Optimization(long beforeBytes, long afterBytes) {
    }

    private final DatabaseManager database;
    private final FileSpool spool;
    private final BackupService backups;
    private final Runnable changed;

    public StorageMaintenance(DatabaseManager database, FileSpool spool, BackupService backups, Runnable changed) {
        this.database = Objects.requireNonNull(database);
        this.spool = Objects.requireNonNull(spool);
        this.backups = Objects.requireNonNull(backups);
        this.changed = Objects.requireNonNull(changed);
    }

    private static long scalar(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            if (!rows.next())
                throw new SQLException("Missing storage statistic");
            return rows.getLong(1);
        }
    }

    private Path path() {
        return database.getDatabasePath().toAbsolutePath().normalize();
    }

    private static long size(Path path) throws IOException {
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ? Files.size(path) : 0;
    }

    private long sidecars() throws IOException {
        return Math.addExact(Math.addExact(size(Path.of(path() + "-wal")), size(Path.of(path() + "-shm"))),
                size(Path.of(path() + "-journal")));
    }

    private long otherProfileBytes() throws IOException {
        Path db = path();
        long bytes = 0, count = 0;
        try (var files = Files.walk(db.getParent())) {
            var iterator = files.iterator();
            while (iterator.hasNext()) {
                if (Thread.currentThread().isInterrupted())
                    throw new IOException("Storage scan interrupted");
                Path p = iterator.next();
                if (++count > 8192)
                    throw new IOException("Profile storage scan limit exceeded");
                if (p.equals(db) || p.equals(Path.of(db + "-wal")) || p.equals(Path.of(db + "-shm"))
                        || p.equals(Path.of(db + "-journal")))
                    continue;
                bytes = Math.addExact(bytes, size(p));
            }
        }
        return bytes;
    }

    public Report report() throws Exception {
        long history, local, localReserved, relayText, relayFile, relayReserved, localCount, relayCount, freePages,
                quota;
        try (var c = database.getConnection()) {
            c.setAutoCommit(false);
            freePages = Math.multiplyExact(scalar(c, "PRAGMA freelist_count"), scalar(c, "PRAGMA page_size"));
            history = scalar(c,
                    "SELECT COALESCE(SUM(length(encrypted_payload)+COALESCE(length(local_payload),0)+COALESCE(length(attachment_metadata),0)),0) FROM messages")
                    + scalar(c, "SELECT COALESCE(SUM(length(local_payload)),0) FROM message_edits");
            local = scalar(c, "SELECT COALESCE(SUM(stored_bytes),0) FROM file_spools");
            localReserved = scalar(c, "SELECT COALESCE(SUM(reserved_bytes),0) FROM file_spools");
            localCount = scalar(c, "SELECT COUNT(*) FROM file_spools");
            relayText = scalar(c, "SELECT COALESCE(SUM(stored_bytes),0) FROM relay_reservations WHERE kind='MESSAGE'");
            relayFile = scalar(c, "SELECT COALESCE(SUM(stored_bytes),0) FROM relay_reservations WHERE kind='FILE'");
            relayReserved = scalar(c, "SELECT COALESCE(SUM(reserved_bytes),0) FROM relay_reservations");
            relayCount = scalar(c, "SELECT COUNT(*) FROM relay_reservations");
            c.commit();
        }
        quota = spool.policy().quotaBytes();
        var backupUsage = backups.usage();
        return new Report(size(path()), sidecars(), otherProfileBytes(), Files.getFileStore(path()).getUsableSpace(),
                freePages, history, local, localReserved, relayText, relayFile, relayReserved, quota, localCount,
                relayCount, backupUsage);
    }

    public FileSpool.Cleanup clean(long completedBefore, boolean includeUnexported, boolean confirmed)
            throws SQLException {
        var result = spool.cleanDelivered(completedBefore, includeUnexported, confirmed);
        if (result.transfers() > 0)
            changed.run();
        return result;
    }

    private static void checkpoint(Statement statement, String busyMessage) throws SQLException {
        try (var rows = statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
            if (!rows.next() || rows.getInt(1) != 0)
                throw new SQLException(busyMessage);
        }
    }

    public Optimization optimize(boolean confirmed) throws Exception {
        if (!confirmed)
            throw new IllegalArgumentException("Storage optimization requires confirmation");
        long before, after;
        synchronized (spool) {
            try (var c = database.getConnection(); var statement = c.createStatement()) {
                if (scalar(c, "SELECT COUNT(*) FROM file_spools WHERE state<>'COMPLETE'") > 0 || scalar(c,
                        "SELECT COUNT(*) FROM file_offers WHERE state IN ('PENDING','ACCEPTED') AND delivered=0") > 0
                        || scalar(c, "SELECT COUNT(*) FROM relay_reservations WHERE committed=0") > 0)
                    throw new IllegalStateException("Active transfers or relay uploads; optimize later");
                long outstanding = scalar(c, "SELECT COALESCE(SUM(reserved_bytes-stored_bytes),0) FROM file_spools")
                        + scalar(c, "SELECT COALESCE(SUM(reserved_bytes-stored_bytes),0) FROM relay_reservations");
                before = Math.multiplyExact(scalar(c, "PRAGMA page_count"), scalar(c, "PRAGMA page_size"));
                long required = Math.addExact(Math.addExact(Math.multiplyExact(before, 2), outstanding),
                        FileStoragePolicy.DISK_RESERVE);
                if (Files.getFileStore(path()).getUsableSpace() < required)
                    throw new IOException("Insufficient disk space for database optimization");
                if (Thread.currentThread().isInterrupted())
                    throw new InterruptedException();
                statement.execute("PRAGMA busy_timeout=1000");
                checkpoint(statement, "Database checkpoint is busy; optimize later");
                if (Files.getFileStore(path()).getUsableSpace() < required)
                    throw new IOException("Insufficient disk space after database checkpoint");
                statement.execute("VACUUM");
                checkpoint(statement, "Database optimized, but final checkpoint is busy; retry later");
                after = Math.multiplyExact(scalar(c, "PRAGMA page_count"), scalar(c, "PRAGMA page_size"));
            }
        }
        changed.run();
        return new Optimization(before, after);
    }
}
