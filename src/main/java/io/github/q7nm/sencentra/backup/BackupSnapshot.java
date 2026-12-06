package io.github.q7nm.sencentra.backup;

import io.github.q7nm.sencentra.identity.IdentityStorage;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Objects;

public final class BackupSnapshot {

    static final int MAGIC = 0x534E534E;
    static final int VERSION = 1;
    static final int MAX_IDENTITY_BYTES = 16 * 1024;

    private BackupSnapshot() {
    }

    public static void create(DatabaseManager source, Path identityFile, VaultManager vault,
            BackupSelection selection, Path workParent, Path destination,
            byte[] recoveryKey)
            throws IOException, SQLException, GeneralSecurityException {
        Objects.requireNonNull(selection);
        Path sourcePath = source.getDatabasePath().toAbsolutePath().normalize();
        if (!Files.isRegularFile(sourcePath, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(identityFile, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Backup requires existing database and identity");
        Path work = Files.getFileStore(workParent).supportsFileAttributeView("posix")
                ? Files.createTempDirectory(workParent, ".sencentra-snapshot-",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                : Files.createTempDirectory(workParent, ".sencentra-snapshot-");
        try {
            Path identity = work.resolve("identity.bin");
            byte[] identityBytes;
            try (var in = Files.newInputStream(identityFile, LinkOption.NOFOLLOW_LINKS)) {
                identityBytes = in.readNBytes(MAX_IDENTITY_BYTES + 1);
            }
            if (identityBytes.length == 0 || identityBytes.length > MAX_IDENTITY_BYTES)
                throw new IOException("Invalid backup identity size");
            Files.write(identity, identityBytes, StandardOpenOption.CREATE_NEW);
            String nodeId = new IdentityStorage(vault, identity).load().nodeId();
            Path database = work.resolve("sencentra.db");
            Files.createFile(database);
            DatabaseManager target = new DatabaseManager(database);
            target.initialize();
            copySelected(sourcePath, target, nodeId, selection);
            Path payload = work.resolve("payload.bin");
            long dbSize = Files.size(database);
            if (dbSize <= 0 || dbSize > BackupArchive.MAX_PAYLOAD_BYTES - 20L - identityBytes.length)
                throw new IOException("Backup database exceeds size limit");
            try (var out = new DataOutputStream(new BufferedOutputStream(
                    Files.newOutputStream(payload, StandardOpenOption.CREATE_NEW)));
                    var in = Files.newInputStream(database)) {
                out.writeInt(MAGIC);
                out.writeInt(VERSION);
                out.writeInt(identityBytes.length);
                out.write(identityBytes);
                out.writeLong(dbSize);
                if (in.transferTo(out) != dbSize)
                    throw new IOException("Backup database size changed");
            }
            BackupArchive.write(payload, destination, vault, recoveryKey);
        } finally {
            try (var paths = Files.walk(work)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
    }

    private static void copySelected(Path source, DatabaseManager target, String nodeId,
            BackupSelection selection) throws SQLException {
        try (var connection = target.getConnection()) {
            try (var statement = connection.createStatement();
                    var rows = statement.executeQuery("PRAGMA main.journal_mode=DELETE")) {
                if (!rows.next() || !"delete".equalsIgnoreCase(rows.getString(1)))
                    throw new SQLException("Backup database must use DELETE journaling");
            }
            try (var attach = connection.prepareStatement("ATTACH DATABASE ? AS source")) {
                attach.setString(1, source.toUri().toASCIIString() + "?mode=ro");
                attach.execute();
            }
            connection.setAutoCommit(false);
            try (var sql = connection.createStatement()) {
                if (headerValue(sql, "main", "user_version") != headerValue(sql, "source", "user_version")
                        || headerValue(sql, "main", "application_id") != headerValue(sql, "source", "application_id"))
                    throw new SQLException("Unsupported backup database schema");
                if (selection.contacts())
                    sql.executeUpdate("""
                            INSERT INTO contacts SELECT * FROM source.contacts
                            """);
                if (selection.directory() || selection.contacts()) {
                    sql.executeUpdate("""
                            INSERT INTO peers
                            SELECT node_id,public_key,display_name,nickname,first_seen,last_seen
                            FROM source.peers
                            """
                            + (selection.directory() ? "" : " WHERE node_id IN (SELECT node_id FROM main.contacts)"));
                    sql.executeUpdate("""
                            INSERT INTO offline_peer_keys SELECT k.* FROM source.offline_peer_keys k
                            JOIN main.peers p ON p.node_id=k.node_id AND p.public_key=k.identity_key
                            """);
                    if (selection.directory()) {
                        sql.executeUpdate("""
                                INSERT INTO peer_addresses SELECT a.* FROM source.peer_addresses a
                                JOIN main.peers p ON p.node_id=a.node_id
                                """);
                    }
                }
                if (selection.settings())
                    sql.executeUpdate("""
                            INSERT INTO settings SELECT * FROM source.settings
                            WHERE setting_key NOT GLOB 'profile_*' AND setting_key NOT GLOB 'backup_*'
                            """);
                if (selection.profile())
                    sql.executeUpdate(
                            """
                                    INSERT INTO settings SELECT * FROM source.settings WHERE setting_key IN ('profile_name','profile_details_v1')
                                    """);
                copyHistory(connection, nodeId, selection.history(), selection.attachments());
                try (var rows = sql.executeQuery("PRAGMA main.foreign_key_check")) {
                    if (rows.next())
                        throw new SQLException("Backup foreign key check failed");
                }
                try (var rows = sql.executeQuery("PRAGMA main.integrity_check")) {
                    if (!rows.next() || !"ok".equals(rows.getString(1)) || rows.next())
                        throw new SQLException("Backup database integrity check failed");
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    private static int headerValue(Statement sql, String database, String field) throws SQLException {
        try (var rows = sql.executeQuery("PRAGMA " + database + "." + field)) {
            if (!rows.next())
                throw new SQLException("Missing database header field: " + field);
            return rows.getInt(1);
        }
    }

    private static void copyHistory(Connection c, String nodeId, boolean history, boolean attachments)
            throws SQLException {
        String visible = history ? "m.status<>'DELETED' AND (m.control=0 OR m.attachment_metadata IS NOT NULL)" : "0";
        try (var copy = c.prepareStatement("""
                INSERT INTO messages(message_id,source_id,destination_id,encrypted_payload,local_payload,
                    created_at,status,next_attempt_at,unread,control,read_receipt_pending,file_offer_record,
                    attachment_metadata,attachment_terminal,depends_on)
                SELECT m.message_id,m.source_id,m.destination_id,X'',
                    CASE WHEN (%1$s) AND m.control=0 AND m.file_offer_record=0 THEN m.local_payload END,
                    CASE WHEN (%1$s) THEN m.created_at ELSE 0 END,
                    CASE WHEN NOT (%1$s) THEN 'DELETED'
                         WHEN m.source_id=? AND m.file_offer_record=1 AND f.delivered=1
                              AND m.status IN ('QUEUED','SENT') THEN 'DELIVERED'
                         WHEN m.source_id=? AND m.status IN ('QUEUED','SENT') THEN 'EXPIRED'
                         ELSE m.status END,
                    0,CASE WHEN (%1$s) THEN m.unread ELSE 0 END,m.control,0,m.file_offer_record,
                    CASE WHEN (%1$s) THEN m.attachment_metadata END,
                    CASE WHEN (%1$s) AND m.attachment_metadata IS NOT NULL THEN
                        CASE WHEN f.delivered=1 THEN NULL
                             WHEN f.state IN ('REJECTED','CANCELLED','EXPIRED') THEN f.state
                             ELSE COALESCE(m.attachment_terminal,'EXPIRED') END END,
                    NULL
                FROM source.messages m LEFT JOIN source.file_offers f ON f.transfer_id=m.message_id
                WHERE m.source_id=? OR m.destination_id=?
                """.formatted(visible))) {
            for (int i = 1; i <= 4; i++)
                copy.setString(i, nodeId);
            copy.executeUpdate();
        }
        try (var sql = c.createStatement()) {
            sql.executeUpdate("""
                    INSERT INTO message_edits
                    SELECT e.* FROM source.message_edits e JOIN main.messages m ON m.message_id=e.message_id
                    WHERE m.status<>'DELETED'
                    """);
            sql.executeUpdate("""
                    INSERT INTO file_offers(transfer_id,source_id,destination_id,state,created_at,
                        last_progress_at,terminal_at,source_revision,destination_revision,source_paused,
                        destination_paused,next_chunk,delivered,next_attempt_at)
                    SELECT f.transfer_id,f.source_id,f.destination_id,f.state,f.created_at,
                        f.last_progress_at,f.terminal_at,f.source_revision,f.destination_revision,0,0,
                        f.next_chunk,1,0
                    FROM source.file_offers f JOIN main.messages m ON m.message_id=f.transfer_id
                    WHERE f.delivered=1 AND m.status<>'DELETED' AND m.attachment_metadata IS NOT NULL
                        AND m.source_id=f.source_id AND m.destination_id=f.destination_id
                    """);
            if (attachments) {
                sql.executeUpdate("""
                        INSERT INTO file_spools(transfer_id,source_id,destination_id,direction,state,
                            sealed_metadata,reserved_bytes,stored_bytes,completed_at,exported_at)
                        SELECT s.transfer_id,s.source_id,s.destination_id,s.direction,s.state,
                            s.sealed_metadata,s.reserved_bytes,s.stored_bytes,s.completed_at,NULL
                        FROM source.file_spools s JOIN main.file_offers f ON f.transfer_id=s.transfer_id
                        WHERE s.state='COMPLETE' AND f.source_id=s.source_id AND f.destination_id=s.destination_id
                        """);
                sql.executeUpdate("""
                        INSERT INTO file_spool_chunks SELECT ch.* FROM source.file_spool_chunks ch
                        JOIN main.file_spools s ON s.transfer_id=ch.transfer_id
                        """);
            }
        }
        for (String table : new String[] { "pending_message_deletions", "pending_file_cancels" }) {
            try (var copy = c.prepareStatement("INSERT INTO " + table + " SELECT * FROM source." + table
                    + " WHERE source_id=? OR destination_id=?")) {
                copy.setString(1, nodeId);
                copy.setString(2, nodeId);
                copy.executeUpdate();
            }
        }
    }
}
