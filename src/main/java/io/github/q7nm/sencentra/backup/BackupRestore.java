package io.github.q7nm.sencentra.backup;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import io.github.q7nm.sencentra.app.profile.ProfileService;
import io.github.q7nm.sencentra.config.ProfileLock;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.identity.IdentityStorage;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

public final class BackupRestore {

    private BackupRestore() {
    }

    public record Result(String nodeId, Path previousProfile) {
    }

    public static Result restore(Path archive, Path profile, char[] password, boolean replaceExisting)
            throws IOException, SQLException, GeneralSecurityException {
        return restoreInternal(archive, profile, password, null, null, replaceExisting);
    }

    public static Result restoreWithRecovery(Path archive, Path profile, byte[] recoveryKey, char[] newPassword,
            boolean replaceExisting) throws IOException, SQLException, GeneralSecurityException {
        if (recoveryKey == null)
            throw new IllegalArgumentException("Missing recovery key");
        return restoreInternal(archive, profile, null, recoveryKey, newPassword, replaceExisting);
    }

    private static Result restoreInternal(Path archive, Path requestedProfile, char[] password, byte[] recoveryKey,
            char[] newPassword, boolean replaceExisting) throws IOException, SQLException, GeneralSecurityException {
        try (var lock = ProfileLock.acquire(requestedProfile)) {
            return restoreLocked(archive, lock, password, recoveryKey, newPassword, replaceExisting);
        }
    }

    public static Result restoreLocked(Path archive, ProfileLock lock, char[] password, byte[] recoveryKey,
            char[] newPassword, boolean replaceExisting) throws IOException, SQLException, GeneralSecurityException {
        Objects.requireNonNull(lock);
        lock.recoverInterruptedReplacement();
        Path profile = lock.profile(), previous = lock.previousProfile();
        boolean exists = Files.exists(profile, LinkOption.NOFOLLOW_LINKS);
        if (exists && !replaceExisting)
            throw new FileAlreadyExistsException(profile.toString());
        if (Files.exists(previous, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Retained previous profile must be moved aside before another restore: " + previous);
        Path parent = profile.getParent();
        Path work = Files.getFileStore(parent).supportsFileAttributeView("posix")
                ? Files.createTempDirectory(parent, ".sencentra-restore-",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                : Files.createTempDirectory(parent, ".sencentra-restore-");
        try {
            Path stage = work.resolve("archive");
            if (recoveryKey == null)
                BackupArchive.restore(archive, stage, password);
            else
                BackupArchive.restoreWithRecovery(archive, stage, recoveryKey, newPassword);
            Path prepared = work.resolve("profile");
            privateDirectory(prepared);
            Path keys = prepared.resolve("keys");
            privateDirectory(keys);
            Files.move(stage.resolve("vault.bin"), keys.resolve("vault.bin"));
            Path database = prepared.resolve("sencentra.db");
            unpack(stage.resolve("payload.bin"), keys.resolve("identity.bin"), database);
            String nodeId;
            try (var vault = new VaultManager(keys.resolve("vault.bin"))) {
                vault.unlock(recoveryKey == null ? password : newPassword);
                var identity = new IdentityStorage(vault, keys.resolve("identity.bin")).load();
                nodeId = identity.nodeId();
                OfflineEncryptionService.verifyBundle(new OfflineEncryptionService(identity, vault).publicBundle(),
                        nodeId);
                validateDatabase(database, work.resolve("expected.db"), nodeId, vault);
                new ProfileService(nodeId, new SettingsStorage(new DatabaseManager(database)), vault, () -> {
                });
            }
            for (Path path : new Path[] { keys.resolve("vault.bin"), keys.resolve("identity.bin"), database }) {
                try (var channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
                    channel.force(true);
                }
            }
            if (Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("Restore interrupted");
            if (exists)
                Files.move(profile, previous, StandardCopyOption.ATOMIC_MOVE);
            try {
                Files.move(prepared, profile, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException | RuntimeException e) {
                if (exists) {
                    try {
                        Files.move(previous, profile, StandardCopyOption.ATOMIC_MOVE);
                    } catch (IOException rollback) {
                        e.addSuppressed(rollback);
                    }
                }
                throw e;
            }
            return new Result(nodeId, exists ? previous : null);
        } finally {
            try (var paths = Files.walk(work)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
    }

    private static void privateDirectory(Path path) throws IOException {
        if (Files.getFileStore(path.getParent()).supportsFileAttributeView("posix"))
            Files.createDirectory(path,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        else
            Files.createDirectory(path);
    }

    private static void privateFile(Path path) throws IOException {
        if (Files.getFileStore(path.getParent()).supportsFileAttributeView("posix"))
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        else
            Files.createFile(path);
    }

    private static void unpack(Path payload, Path identity, Path database) throws IOException {
        long payloadSize = Files.size(payload);
        try (var input = new DataInputStream(new BufferedInputStream(Files.newInputStream(payload)))) {
            if (input.readInt() != BackupSnapshot.MAGIC || input.readInt() != BackupSnapshot.VERSION)
                throw new IOException("Unsupported backup snapshot");
            int identityLength = input.readInt();
            if (identityLength <= 0 || identityLength > BackupSnapshot.MAX_IDENTITY_BYTES)
                throw new IOException("Invalid backup identity length");
            byte[] identityBytes = new byte[identityLength];
            input.readFully(identityBytes);
            long databaseLength = input.readLong();
            if (databaseLength <= 0 || databaseLength > BackupArchive.MAX_PAYLOAD_BYTES
                    || databaseLength != payloadSize - 20L - identityLength)
                throw new IOException("Invalid backup database length");
            privateFile(identity);
            Files.write(identity, identityBytes);
            privateFile(database);
            try (var output = new BufferedOutputStream(Files.newOutputStream(database))) {
                long remaining = databaseLength;
                byte[] buffer = new byte[1024 * 1024];
                try {
                    while (remaining > 0) {
                        if (Thread.currentThread().isInterrupted())
                            throw new InterruptedIOException("Restore interrupted");
                        int count = (int) Math.min(buffer.length, remaining);
                        input.readFully(buffer, 0, count);
                        output.write(buffer, 0, count);
                        remaining -= count;
                    }
                    if (input.read() != -1)
                        throw new IOException("Trailing snapshot data");
                } finally {
                    Arrays.fill(buffer, (byte) 0);
                }
            }
        }
    }

    private static Map<String, String> schema(Connection connection) throws SQLException {
        var result = new TreeMap<String, String>();
        try (var sql = connection.createStatement();
                var rows = sql.executeQuery(
                        "SELECT type,name,tbl_name,sql FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%'")) {
            while (rows.next())
                result.put(rows.getString(1) + ":" + rows.getString(2), rows.getString(3) + ":" + rows.getString(4));
        }
        return result;
    }

    private static int headerValue(Connection connection, String field) throws SQLException {
        try (var sql = connection.createStatement(); var rows = sql.executeQuery("PRAGMA " + field)) {
            if (!rows.next())
                throw new SQLException("Missing database header field: " + field);
            return rows.getInt(1);
        }
    }

    private static void empty(Connection connection, String query) throws SQLException {
        try (var sql = connection.createStatement(); var rows = sql.executeQuery(query)) {
            if (rows.next())
                throw new SQLException("Backup contains invalid or active data");
        }
    }

    private static void validateDatabase(Path database, Path expected, String nodeId, VaultManager vault)
            throws SQLException, IOException, GeneralSecurityException {
        var reference = new DatabaseManager(expected);
        reference.initialize();
        try (var known = reference.getConnection();
                var actual = DriverManager
                        .getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=ro");
                var sql = actual.createStatement()) {
            sql.execute("PRAGMA query_only=ON");
            sql.execute("PRAGMA trusted_schema=OFF");
            if (headerValue(known, "user_version") != headerValue(actual, "user_version")
                    || headerValue(known, "application_id") != headerValue(actual, "application_id")
                    || !schema(known).equals(schema(actual)))
                throw new SQLException("Unsupported backup database schema");
            try (var rows = sql.executeQuery("PRAGMA integrity_check")) {
                if (!rows.next() || !"ok".equals(rows.getString(1)) || rows.next())
                    throw new SQLException("Backup database integrity check failed");
            }
            empty(actual, "PRAGMA foreign_key_check");
            for (String table : new String[] { "relay_reservations", "relay_chunks", "relay_receipts",
                    "relay_file_receipts", "neighbors", "offline_placements", "offline_placement_history",
                    "offline_imports", "file_shard_placements", "file_shard_imports", "file_chunk_confirmations" }) {
                empty(actual, "SELECT 1 FROM " + table + " LIMIT 1");
            }
            empty(actual, """
                    SELECT 1 FROM messages WHERE status IN ('QUEUED','SENT')
                        OR next_attempt_at<>0 OR read_receipt_pending<>0 OR depends_on IS NOT NULL
                        OR length(encrypted_payload)<>0 OR (file_offer_record=1 AND local_payload IS NOT NULL)
                        OR (status='DELETED' AND (local_payload IS NOT NULL OR attachment_metadata IS NOT NULL))
                    LIMIT 1
                    """);
            empty(actual, """
                    SELECT 1 FROM messages WHERE status NOT IN ('RECEIVED','DELIVERED','READ','EXPIRED','DELETED')
                        OR (status<>'DELETED' AND control=0 AND
                            (local_payload IS NULL OR length(local_payload)=0 OR file_offer_record<>0
                                OR attachment_metadata IS NOT NULL))
                        OR (status<>'DELETED' AND control=1 AND
                            (file_offer_record<>1 OR attachment_metadata IS NULL))
                        OR (status='DELETED' AND unread<>0)
                        OR (unread<>0 AND status<>'RECEIVED')
                    LIMIT 1
                    """);
            try (var q = actual.prepareStatement("""
                    SELECT 1 FROM messages WHERE status<>'DELETED' AND
                        ((status='RECEIVED' AND destination_id<>?)
                            OR (status IN ('DELIVERED','READ','EXPIRED') AND source_id<>?))
                    LIMIT 1
                    """)) {
                q.setString(1, nodeId);
                q.setString(2, nodeId);
                try (var rows = q.executeQuery()) {
                    if (rows.next())
                        throw new SQLException("Invalid restored message direction");
                }
            }
            empty(actual, """
                    SELECT 1 FROM file_offers f JOIN messages m ON m.message_id=f.transfer_id
                    WHERE f.delivered<>1 OR f.next_attempt_at<>0 OR f.source_paused<>0 OR f.destination_paused<>0
                        OR m.status='DELETED' OR m.attachment_metadata IS NULL
                        OR m.source_id<>f.source_id OR m.destination_id<>f.destination_id LIMIT 1
                    """);
            empty(actual, """
                    SELECT 1 FROM file_spools s LEFT JOIN file_offers f ON f.transfer_id=s.transfer_id
                    WHERE f.transfer_id IS NULL OR s.state<>'COMPLETE' OR s.exported_at IS NOT NULL
                        OR s.source_id<>f.source_id OR s.destination_id<>f.destination_id
                        OR s.stored_bytes<>s.reserved_bytes LIMIT 1
                    """);
            empty(actual, "SELECT 1 FROM settings WHERE setting_key GLOB 'backup_*' LIMIT 1");
            try (var q = actual.prepareStatement("""
                    SELECT 1 FROM messages WHERE source_id<>? AND destination_id<>? LIMIT 1
                    """)) {
                q.setString(1, nodeId);
                q.setString(2, nodeId);
                try (var rows = q.executeQuery()) {
                    if (rows.next())
                        throw new SQLException("History belongs to another identity");
                }
            }
            byte[] historyKey = vault.deriveKey("history");
            try (var history = new HistoryEncryptionService(historyKey)) {
                verifyHistory(actual, history);
            } finally {
                Arrays.fill(historyKey, (byte) 0);
            }
            try (var spool = FileSpool.open(new DatabaseManager(database), nodeId, vault);
                    var rows = sql.executeQuery("SELECT transfer_id FROM file_spools ORDER BY transfer_id")) {
                while (rows.next()) {
                    if (Thread.currentThread().isInterrupted())
                        throw new InterruptedIOException("Restore interrupted");
                    spool.verifyComplete(rows.getString(1));
                }
            }
        }
    }

    private static void verifyHistory(Connection c, HistoryEncryptionService history)
            throws SQLException, IOException, GeneralSecurityException {
        empty(c, """
                SELECT 1 FROM messages WHERE length(local_payload)>524317
                    OR length(attachment_metadata)>8192 LIMIT 1
                """);
        empty(c, "SELECT 1 FROM message_edits WHERE length(local_payload)>524317 LIMIT 1");
        try (var sql = c.createStatement(); var rows = sql.executeQuery("""
                SELECT message_id,source_id,destination_id,local_payload,0,0
                FROM messages WHERE local_payload IS NOT NULL
                UNION ALL
                SELECT message_id,source_id,destination_id,attachment_metadata,1,0
                FROM messages WHERE attachment_metadata IS NOT NULL
                UNION ALL
                SELECT m.message_id,m.source_id,m.destination_id,e.local_payload,2,e.revision
                FROM message_edits e JOIN messages m ON m.message_id=e.message_id
                """)) {
            while (rows.next()) {
                if (Thread.currentThread().isInterrupted())
                    throw new InterruptedIOException("Restore interrupted");
                String id = rows.getString(1), from = rows.getString(2), to = rows.getString(3);
                byte[] plain = history.decrypt(rows.getBytes(4), id, from, to);
                try {
                    if (rows.getInt(5) == 1) {
                        var manifest = FileAttachmentMetadata.decode(plain).manifest();
                        if (!id.equals(manifest.transferId()) || !from.equals(manifest.sourceId())
                                || !to.equals(manifest.destinationId()))
                            throw new GeneralSecurityException("Backup attachment context mismatch");
                    } else {
                        var content = MessageContent.decode(plain);
                        if (rows.getInt(5) == 2) {
                            if (!content.isEdit() || !id.equals(content.editMessageId())
                                    || rows.getLong(6) != content.revision())
                                throw new GeneralSecurityException("Invalid backup message revision");
                        } else if (content.validateFor(id).isControl()) {
                            throw new GeneralSecurityException("Unexpected backup message control");
                        }
                    }
                } catch (IllegalArgumentException e) {
                    throw new GeneralSecurityException("Invalid backup history content", e);
                } finally {
                    Arrays.fill(plain, (byte) 0);
                }
            }
        }
    }
}
