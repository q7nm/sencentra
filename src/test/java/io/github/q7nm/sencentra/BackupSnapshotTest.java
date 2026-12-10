package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.backup.BackupArchive;
import io.github.q7nm.sencentra.backup.BackupSelection;
import io.github.q7nm.sencentra.backup.BackupSnapshot;
import io.github.q7nm.sencentra.config.preferences.AppearanceTheme;
import io.github.q7nm.sencentra.identity.IdentityManager;
import io.github.q7nm.sencentra.identity.IdentityStorage;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

@Tag("component")
@Tag("backup-snapshot")
@Timeout(180)
final class BackupSnapshotTest {

    @Test
    void exportsConsistentSelectedSnapshot(@TempDir Path root) throws Exception {
        char[] password = "snapshot-password".toCharArray();
        try (var vault = new VaultManager(root.resolve("keys/vault.bin"))) {
            vault.create(password);
            Path identityFile = root.resolve("keys/identity.bin");
            var identity = new IdentityManager(new IdentityStorage(vault, identityFile)).createIdentity();
            String local = identity.nodeId(), peer = "a".repeat(64), other = "b".repeat(64);
            DatabaseManager source = new DatabaseManager(root.resolve("source.db"));
            source.initialize();
            try (var c = source.getConnection()) {
                text(c, "PRAGMA journal_mode", "delete");
            }
            source.initializeRuntime();
            source.initializeRuntime();
            try (var c = source.getConnection()) {
                text(c, "PRAGMA journal_mode", "wal");
                eq(c, "PRAGMA synchronous", 2);
                eq(c, "PRAGMA user_version", 1);
                eq(c, "PRAGMA application_id", 0x534E4442);
            }
            for (int oldVersion : new int[] { 1, 15 }) {
                var obsolete = new DatabaseManager(root.resolve("obsolete-" + oldVersion + ".db"));
                try (var c = obsolete.getConnection(); var sql = c.createStatement()) {
                    sql.execute("CREATE TABLE old_data(value TEXT)");
                    sql.execute("PRAGMA user_version = " + oldVersion);
                }
                boolean rejected = false;
                try {
                    obsolete.initialize();
                } catch (SQLException expected) {
                    rejected = true;
                }
                assertTrue(rejected, "Obsolete database accepted");
                try (var c = obsolete.getConnection()) {
                    eq(c, "PRAGMA user_version", oldVersion);
                    eq(c, "PRAGMA application_id", 0);
                }
            }
            var settings = new SettingsStorage(source);
            assertTrue(AppearanceTheme.load(settings) == AppearanceTheme.SYSTEM, "Default appearance");
            for (var theme : AppearanceTheme.values()) {
                theme.save(settings);
                assertTrue(AppearanceTheme.load(settings) == theme, "Appearance round trip");
            }
            settings.saveSetting("appearance_theme", "invalid");
            assertTrue(AppearanceTheme.load(settings) == AppearanceTheme.SYSTEM, "Unknown appearance fallback");
            AppearanceTheme.DARK.save(settings);
            try (var c = source.getConnection(); var s = c.createStatement()) {
                s.executeUpdate("INSERT INTO peers VALUES('" + peer + "',X'01','peer',NULL,1,2),('" + other
                        + "',X'02','other',NULL,1,2)");
                s.executeUpdate("INSERT INTO contacts VALUES('" + peer + "','contact',NULL,NULL,1)");
                s.executeUpdate("INSERT INTO offline_peer_keys VALUES('" + peer + "',X'01',zeroblob(32),zeroblob(64))");
                s.executeUpdate("INSERT INTO peer_addresses(node_id,host,port) VALUES('" + peer
                        + "','localhost',1234),('" + other + "','localhost',1235)");
                s.executeUpdate(
                        "INSERT INTO settings VALUES('profile_name','profile'),('profile_details_v1','opaque-fixture'),('max_relay_file_bytes','0'),('backup_enabled','true')");
                s.executeUpdate("INSERT INTO relay_reservations VALUES('relay','" + peer + "','" + other
                        + "','FILE',100,3,100,200,1)");
                s.executeUpdate("INSERT INTO relay_chunks VALUES('relay',0,X'010203')");
                s.executeUpdate("INSERT INTO neighbors VALUES('" + peer + "','localhost',1234)");
                s.executeUpdate(
                        """
                                INSERT INTO messages(message_id,source_id,destination_id,encrypted_payload,local_payload,
                                    created_at,status,next_attempt_at,unread,control,read_receipt_pending,file_offer_record,attachment_metadata)
                                VALUES ('text','%1$s','%2$s',X'AA',X'BB',1,'DELIVERED',0,0,0,0,0,NULL),
                                    ('queued','%1$s','%2$s',X'AA',X'BB',2,'QUEUED',99,0,0,0,0,NULL),
                                    ('active','%1$s','%2$s',X'AA',X'CC',3,'SENT',99,0,1,0,1,X'DD'),
                                    ('done','%2$s','%1$s',X'AA',X'CC',4,'RECEIVED',0,1,1,1,1,X'DD'),
                                    ('hidden','%2$s','%1$s',X'AA',X'CC',5,'RECEIVED',0,0,1,0,0,NULL),
                                    ('deleted','%2$s','%1$s',X'AA',X'CC',6,'DELETED',0,0,0,0,0,NULL)
                                """
                                .formatted(local, peer));
                s.executeUpdate("INSERT INTO message_edits VALUES('text',1,X'FF')");
                s.executeUpdate("INSERT INTO pending_message_deletions VALUES('late','" + peer + "','" + local + "')");
                s.executeUpdate(
                        """
                                INSERT INTO file_offers(transfer_id,source_id,destination_id,state,created_at,delivered,next_chunk)
                                VALUES ('active','%1$s','%2$s','ACCEPTED',3,0,0),
                                    ('done','%2$s','%1$s','ACCEPTED',4,1,1)
                                """
                                .formatted(local, peer));
                s.executeUpdate("""
                        INSERT INTO file_spools(transfer_id,source_id,destination_id,direction,state,sealed_metadata,
                            reserved_bytes,stored_bytes,completed_at,exported_at)
                        VALUES ('active','%1$s','%2$s','OUT','COMPLETE',X'01',100,31,3,NULL),
                            ('done','%2$s','%1$s','IN','COMPLETE',X'01',100,31,4,5)
                        """.formatted(local, peer));
                s.executeUpdate(
                        "INSERT INTO file_spool_chunks VALUES('active',0,zeroblob(30)),('done',0,zeroblob(30))");
            }
            AppearanceTheme.LIGHT.save(settings);
            Path defaults;
            try (var reader = source.getConnection()) {
                reader.setAutoCommit(false);
                text(reader, "SELECT setting_value FROM settings WHERE setting_key='appearance_theme'", "LIGHT");
                AppearanceTheme.DARK.save(settings);
                text(reader, "SELECT setting_value FROM settings WHERE setting_key='appearance_theme'", "LIGHT");
                assertTrue(Files.size(Path.of(source.getDatabasePath() + "-wal")) > 32,
                        "Expected committed data in WAL");
                defaults = snapshot(root, source, identityFile, vault, BackupSelection.defaults(), "default", password,
                        local);
                reader.commit();
            }
            try (var c = new DatabaseManager(defaults).getConnection()) {
                text(c, "PRAGMA journal_mode", "delete");
                text(c, "PRAGMA integrity_check", "ok");
                eq(c, "SELECT count(*) FROM contacts", 1);
                eq(c, "SELECT count(*) FROM peers", 2);
                eq(c, "SELECT count(*) FROM offline_peer_keys", 1);
                eq(c, "SELECT count(*) FROM peer_addresses", 2);
                eq(c, "SELECT count(*) FROM settings", 4);
                assertTrue(
                        AppearanceTheme
                                .load(new SettingsStorage(new DatabaseManager(defaults))) == AppearanceTheme.DARK,
                        "Appearance included in settings backup");
                eq(c, "SELECT count(*) FROM settings WHERE setting_key='profile_details_v1'", 1);
                eq(c, "SELECT count(*) FROM settings WHERE setting_key='backup_enabled'", 0);
                eq(c, "SELECT count(*) FROM messages WHERE status='DELETED' AND local_payload IS NULL", 2);
                eq(c, "SELECT count(*) FROM messages WHERE message_id='queued' AND status='EXPIRED' AND local_payload=X'BB'",
                        1);
                eq(c, "SELECT count(*) FROM messages WHERE message_id='active' AND attachment_terminal='EXPIRED' AND local_payload IS NULL",
                        1);
                eq(c, "SELECT count(*) FROM messages WHERE length(encrypted_payload)>0 OR next_attempt_at<>0 OR read_receipt_pending<>0",
                        0);
                eq(c, "SELECT count(*) FROM message_edits", 1);
                eq(c, "SELECT count(*) FROM file_offers WHERE delivered=1", 1);
                eq(c, "SELECT count(*) FROM file_spools", 0);
                eq(c, "SELECT count(*) FROM relay_reservations", 0);
                eq(c, "SELECT count(*) FROM relay_chunks", 0);
                eq(c, "SELECT count(*) FROM neighbors", 0);
                eq(c, "SELECT count(*) FROM pending_message_deletions", 1);
            }
            Path full = snapshot(root, source, identityFile, vault,
                    new BackupSelection(true, false, false, false, true, true), "full", password, local);
            try (var c = new DatabaseManager(full).getConnection()) {
                eq(c, "SELECT count(*) FROM peers", 1);
                eq(c, "SELECT count(*) FROM offline_peer_keys", 1);
                eq(c, "SELECT count(*) FROM peer_addresses", 0);
                eq(c, "SELECT count(*) FROM settings", 0);
                eq(c, "SELECT count(*) FROM file_spools WHERE transfer_id='done' AND exported_at IS NULL", 1);
                eq(c, "SELECT count(*) FROM file_spool_chunks WHERE transfer_id='done'", 1);
                eq(c, "SELECT count(*) FROM file_spool_chunks", 1);
            }
            Path minimal = snapshot(root, source, identityFile, vault,
                    new BackupSelection(false, false, true, false, false, false), "minimal", password, local);
            try (var c = new DatabaseManager(minimal).getConnection()) {
                eq(c, "SELECT count(*) FROM peers", 0);
                eq(c, "SELECT count(*) FROM contacts", 0);
                eq(c, "SELECT count(*) FROM settings WHERE setting_key='profile_name'", 1);
                eq(c, "SELECT count(*) FROM settings WHERE setting_key='profile_details_v1'", 1);
                eq(c, "SELECT count(*) FROM messages WHERE status='DELETED' AND local_payload IS NULL AND attachment_metadata IS NULL AND created_at=0",
                        6);
                eq(c, "SELECT count(*) FROM message_edits", 0);
                eq(c, "SELECT count(*) FROM file_offers", 0);
            }
            try (var c = source.getConnection()) {
                eq(c, "SELECT count(*) FROM relay_chunks", 1);
                eq(c, "SELECT count(*) FROM file_spools", 2);
                eq(c, "SELECT count(*) FROM messages WHERE status='QUEUED'", 1);
            }
            try (var paths = Files.list(root)) {
                assertTrue(paths.noneMatch(p -> p.getFileName().toString().startsWith(".sencentra-snapshot-")),
                        "Snapshot staging leaked");
            }
        } finally {
            Arrays.fill(password, '\0');
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(p);
            }
        }
    }

    private static Path snapshot(Path root, DatabaseManager source, Path identity, VaultManager vault,
            BackupSelection selection, String name, char[] password, String nodeId) throws Exception {
        Path archive = root.resolve(name + ".sencentrabackup");
        BackupSnapshot.create(source, identity, vault, selection, root, archive, null);
        Path stage = root.resolve(name);
        BackupArchive.restore(archive, stage, password);
        Path db = stage.resolve("sencentra.db");
        try (var in = new DataInputStream(Files.newInputStream(stage.resolve("payload.bin")))) {
            assertTrue(in.readInt() == 0x534E534E && in.readInt() == 1, "Invalid snapshot header");
            int size = in.readInt();
            assertTrue(size > 0 && size <= 16384, "Identity size");
            Path restoredIdentity = Files.write(stage.resolve("identity.bin"), in.readNBytes(size));
            try (var restoredVault = new VaultManager(stage.resolve("vault.bin"))) {
                restoredVault.unlock(password);
                assertTrue(new IdentityStorage(restoredVault, restoredIdentity).load().nodeId().equals(nodeId),
                        "Node ID changed");
                assertTrue(Arrays.equals(vault.deriveKey("history"), restoredVault.deriveKey("history")),
                        "Key changed");
            }
            long length = in.readLong();
            assertTrue(Files.copy(in, db) == length, "Database size");
        }
        return db;
    }

    private static void text(Connection c, String query, String expected) throws SQLException {
        try (var s = c.createStatement(); var r = s.executeQuery(query)) {
            assertTrue(r.next() && expected.equalsIgnoreCase(r.getString(1)) && !r.next(), query);
        }
    }

    private static void eq(Connection c, String query, int expected) throws SQLException {
        try (var s = c.createStatement(); var r = s.executeQuery(query)) {
            assertTrue(r.next() && r.getInt(1) == expected, query);
        }
    }
}
