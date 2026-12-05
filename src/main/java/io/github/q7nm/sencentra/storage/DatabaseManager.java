package io.github.q7nm.sencentra.storage;

import io.github.q7nm.sencentra.config.AppPaths;
import io.github.q7nm.sencentra.config.NetworkLimits;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import jdk.jfr.Category;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Threshold;

public class DatabaseManager {

        private static final String JDBC_PREFIX = "jdbc:sqlite:";
        private static final int SCHEMA_VERSION = 1;
        private static final int APPLICATION_ID = 0x534E4442; // SNDB

        private final Path databasePath;

        public DatabaseManager() {
                this.databasePath = AppPaths.getDatabasePath();
        }

        public DatabaseManager(Path database) {
                this.databasePath = database;
        }

        @Name("sencentra.SQLiteConnection")
        @Label("SQLite connection setup")
        @Category({ "Sencentra", "Storage" })
        @Enabled(false)
        @StackTrace(false)
        @Threshold("0 ns")
        private static final class SQLiteConnectionEvent extends Event {
                @Label("Successful")
                boolean successful;
        }

        public Connection getConnection() throws SQLException {
                var event = new SQLiteConnectionEvent();
                if (!event.isEnabled())
                        return openConnection();

                event.begin();
                try {
                        Connection connection = openConnection();
                        event.successful = true;
                        return connection;
                } finally {
                        event.commit();
                }
        }

        private Connection openConnection() throws SQLException {
                Connection connection = DriverManager.getConnection(
                                JDBC_PREFIX + databasePath.toAbsolutePath());

                try (Statement statement = connection.createStatement()) {
                        statement.execute("PRAGMA foreign_keys = ON");
                        statement.execute("PRAGMA busy_timeout = 5000");
                        statement.execute("PRAGMA synchronous = FULL");
                } catch (SQLException | RuntimeException e) {
                        try {
                                connection.close();
                        } catch (SQLException close) {
                                e.addSuppressed(close);
                        }
                        throw e;
                }

                return connection;
        }

        public void initializeRuntime() throws SQLException {
                initialize();
                try (var connection = getConnection(); var statement = connection.createStatement()) {
                        try (var rows = statement.executeQuery("SELECT sqlite_version()")) {
                                if (!rows.next())
                                        throw new SQLException("Missing SQLite version");
                                String version = rows.getString(1);
                                if (version == null)
                                        throw new SQLException("Missing SQLite version");
                                String[] parts = version.split("\\.");
                                try {
                                        int major = Integer.parseInt(parts[0]);
                                        int minor = Integer.parseInt(parts[1]);
                                        int patch = Integer.parseInt(parts[2]);
                                        if (major < 3 || (major == 3 && (minor < 51 || (minor == 51 && patch < 3))))
                                                throw new SQLException("SQLite 3.51.3 or later required for runtime WAL: " + version);
                                } catch (NumberFormatException | IndexOutOfBoundsException error) {
                                        throw new SQLException("Unrecognized SQLite version: " + version, error);
                                }
                        }
                        try (var rows = statement.executeQuery("PRAGMA journal_mode=WAL")) {
                                if (!rows.next() || !"wal".equalsIgnoreCase(rows.getString(1)))
                                        throw new SQLException("Cannot enable WAL for the runtime database");
                        }
                }
        }

        public void initialize() throws SQLException {

                try (Connection connection = getConnection();
                                Statement statement = connection.createStatement()) {
                        connection.setAutoCommit(false);
                        try {
                                int version;
                                try (var result = statement.executeQuery("PRAGMA user_version")) {
                                        result.next();
                                        version = result.getInt(1);
                                }
                                int applicationId;
                                try (var result = statement.executeQuery("PRAGMA application_id")) {
                                        result.next();
                                        applicationId = result.getInt(1);
                                }
                                if (version == SCHEMA_VERSION && applicationId == APPLICATION_ID) {
                                        connection.commit();
                                        return;
                                }
                                boolean existing;
                                try (var result = statement.executeQuery(
                                                "SELECT 1 FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%' LIMIT 1")) {
                                        existing = result.next();
                                }
                                if (version != 0 || applicationId != 0 || existing) {
                                        throw new SQLException(
                                                        "Unsupported Sencentra database schema. Move the database aside and restart; no migration is supported.");
                                }

                                statement.execute("""
                                                CREATE TABLE peers (
                                                    node_id TEXT PRIMARY KEY,
                                                    public_key BLOB NOT NULL,
                                                    display_name TEXT,
                                                    nickname TEXT,
                                                    first_seen INTEGER NOT NULL,
                                                    last_seen INTEGER NOT NULL
                                                )
                                                """);

                                statement.execute(
                                                """
                                                                CREATE TABLE offline_peer_keys (
                                                                    node_id TEXT PRIMARY KEY REFERENCES peers(node_id) ON DELETE CASCADE,
                                                                    identity_key BLOB NOT NULL CHECK (length(identity_key) BETWEEN 1 AND 256),
                                                                    encryption_key BLOB NOT NULL CHECK (length(encryption_key)=32),
                                                                    signature BLOB NOT NULL CHECK (length(signature)=64)
                                                                )
                                                                """);

                                statement.execute("""
                                                CREATE TABLE contacts (
                                                    node_id TEXT PRIMARY KEY,
                                                    nickname TEXT,
                                                    manual_host TEXT,
                                                    manual_port INTEGER,
                                                    created_at INTEGER NOT NULL,
                                                    CHECK ((manual_host IS NULL AND manual_port IS NULL)
                                                        OR (manual_host IS NOT NULL AND manual_port IS NOT NULL
                                                            AND manual_port BETWEEN 1 AND 65535))
                                                )
                                                """);

                                statement.execute("""
                                                CREATE TABLE peer_addresses (
                                                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                                                    node_id TEXT NOT NULL,
                                                    host TEXT NOT NULL,
                                                    port INTEGER NOT NULL,
                                                    last_successful INTEGER,
                                                    announced_at INTEGER NOT NULL DEFAULT 0,
                                                    signature BLOB,
                                                    FOREIGN KEY (node_id)
                                                        REFERENCES peers(node_id)
                                                        ON DELETE CASCADE,
                                                    UNIQUE (node_id, host, port),
                                                    CHECK (port BETWEEN 1 AND 65535)
                                                )
                                                """);

                                statement.execute("""
                                                CREATE TABLE neighbors (
                                                    node_id TEXT PRIMARY KEY,
                                                    host TEXT NOT NULL,
                                                    port INTEGER NOT NULL CHECK (port BETWEEN 1 AND 65535)
                                                )
                                                """);

                                statement.execute(
                                                """
                                                                CREATE TABLE messages (
                                                                    message_id TEXT PRIMARY KEY,
                                                                    source_id TEXT NOT NULL,
                                                                    destination_id TEXT NOT NULL,
                                                                    encrypted_payload BLOB NOT NULL,
                                                                    local_payload BLOB,
                                                                    created_at INTEGER NOT NULL,
                                                                    status TEXT NOT NULL,
                                                                    next_attempt_at INTEGER NOT NULL DEFAULT 0,
                                                                    unread INTEGER NOT NULL DEFAULT 0 CHECK (unread IN (0, 1)),
                                                                    control INTEGER NOT NULL DEFAULT 0 CHECK (control IN (0, 1)),
                                                                    read_receipt_pending INTEGER NOT NULL DEFAULT 0 CHECK (read_receipt_pending IN (0, 1)),
                                                                    file_offer_record INTEGER NOT NULL DEFAULT 0 CHECK(file_offer_record IN (0,1)),
                                                                    attachment_metadata BLOB CHECK(attachment_metadata IS NULL OR length(attachment_metadata) BETWEEN 1 AND 8192),
                                                                    attachment_terminal TEXT CHECK(attachment_terminal IS NULL OR attachment_terminal IN ('REJECTED','CANCELLED','EXPIRED')),
                                                                    depends_on TEXT REFERENCES messages(message_id) ON DELETE CASCADE,
                                                                    CHECK (depends_on IS NULL OR control=1)
                                                                )
                                                                """);

                                statement.execute("""
                                                CREATE TABLE pending_message_deletions (
                                                    message_id TEXT NOT NULL,
                                                    source_id TEXT NOT NULL,
                                                    destination_id TEXT NOT NULL,
                                                    PRIMARY KEY(message_id, source_id, destination_id)
                                                )
                                                """);
                                statement.execute("""
                                                CREATE INDEX idx_pending_deletions_source
                                                ON pending_message_deletions(source_id)
                                                """);

                                statement.execute(
                                                """
                                                                CREATE TABLE pending_file_cancels (
                                                                    transfer_id TEXT NOT NULL, source_id TEXT NOT NULL, destination_id TEXT NOT NULL,
                                                                    expires_at INTEGER NOT NULL,
                                                                    PRIMARY KEY(transfer_id,source_id,destination_id)
                                                                )
                                                                """);
                                statement.execute(
                                                """
                                                                CREATE INDEX idx_pending_file_cancels_expiry ON pending_file_cancels(expires_at)
                                                                """);
                                statement.execute(
                                                """
                                                                CREATE INDEX idx_pending_file_cancels_source ON pending_file_cancels(source_id)
                                                                """);

                                statement.execute(
                                                """
                                                                CREATE TABLE file_offers (
                                                                    transfer_id TEXT PRIMARY KEY REFERENCES messages(message_id),
                                                                    source_id TEXT NOT NULL,
                                                                    destination_id TEXT NOT NULL,
                                                                    state TEXT NOT NULL CHECK(state IN ('PENDING','ACCEPTED','REJECTED','CANCELLED','EXPIRED')),
                                                                    created_at INTEGER NOT NULL,
                                                                    last_progress_at INTEGER NOT NULL DEFAULT 0,
                                                                    terminal_at INTEGER NOT NULL DEFAULT 0,
                                                                    source_revision INTEGER NOT NULL DEFAULT 0 CHECK(source_revision>=0),
                                                                    destination_revision INTEGER NOT NULL DEFAULT 0 CHECK(destination_revision>=0),
                                                                    source_paused INTEGER NOT NULL DEFAULT 0 CHECK(source_paused IN (0,1)),
                                                                    destination_paused INTEGER NOT NULL DEFAULT 0 CHECK(destination_paused IN (0,1)),
                                                                    next_chunk INTEGER NOT NULL DEFAULT 0 CHECK(next_chunk BETWEEN 0 AND 4370),
                                                                    delivered INTEGER NOT NULL DEFAULT 0 CHECK(delivered IN (0,1)),
                                                                    next_attempt_at INTEGER NOT NULL DEFAULT 0,
                                                                    CHECK(source_id<>destination_id)
                                                                )
                                                                """);
                                statement.execute("""
                                                CREATE INDEX idx_file_offers_pending
                                                ON file_offers(destination_id,state,created_at)
                                                """);
                                statement.execute(
                                                """
                                                                CREATE INDEX idx_file_offers_retention ON file_offers(state,delivered,terminal_at,last_progress_at)
                                                                """);
                                statement.execute(
                                                """
                                                                CREATE INDEX idx_file_offers_live ON file_offers(source_id,state,delivered,next_attempt_at)
                                                                """);

                                statement.execute(
                                                """
                                                                CREATE TABLE file_shard_placements (
                                                                    reservation_id TEXT PRIMARY KEY,
                                                                    transfer_id TEXT NOT NULL REFERENCES file_offers(transfer_id) ON DELETE CASCADE,
                                                                    relay_id TEXT NOT NULL,
                                                                    header BLOB NOT NULL CHECK(length(header)=304),
                                                                    state TEXT NOT NULL CHECK(state IN ('UPLOADING','COMMITTING','STORED')),
                                                                    retry_after INTEGER NOT NULL CHECK(retry_after>0),
                                                                    retain_until INTEGER NOT NULL CHECK(retain_until>=retry_after)
                                                                )
                                                                """);
                                statement.execute(
                                                """
                                                                CREATE INDEX idx_file_shard_active ON file_shard_placements(transfer_id,retry_after)
                                                                """);
                                statement.execute(
                                                """
                                                                CREATE INDEX idx_file_shard_retention ON file_shard_placements(retain_until)
                                                                """);
                                statement.execute(
                                                """
                                                                CREATE TABLE file_chunk_confirmations (
                                                                    transfer_id TEXT NOT NULL REFERENCES file_offers(transfer_id) ON DELETE CASCADE,
                                                                    chunk_index INTEGER NOT NULL CHECK(chunk_index>=0 AND chunk_index<4370),
                                                                    PRIMARY KEY(transfer_id,chunk_index)
                                                                )
                                                                """);

                                statement.execute(
                                                """
                                                                CREATE TABLE file_spools (
                                                                    transfer_id TEXT PRIMARY KEY,
                                                                    source_id TEXT NOT NULL,
                                                                    destination_id TEXT NOT NULL,
                                                                    direction TEXT NOT NULL CHECK(direction IN ('IN','OUT')),
                                                                    state TEXT NOT NULL CHECK(state IN ('PREPARING','RECEIVING','COMPLETE')),
                                                                    sealed_metadata BLOB NOT NULL CHECK(length(sealed_metadata) BETWEEN 1 AND 1200),
                                                                    reserved_bytes INTEGER NOT NULL CHECK(reserved_bytes>0),
                                                                    stored_bytes INTEGER NOT NULL CHECK(stored_bytes>=0 AND stored_bytes<=reserved_bytes),
                                                                    completed_at INTEGER,
                                                                    exported_at INTEGER,
                                                                    CHECK (exported_at IS NULL OR state='COMPLETE'),
                                                                    CHECK ((state='COMPLETE')=(completed_at IS NOT NULL)),
                                                                    CHECK (state='COMPLETE' OR (direction='IN' AND state='RECEIVING')
                                                                        OR (direction='OUT' AND state='PREPARING'))
                                                                )
                                                                """);
                                statement.execute(
                                                """
                                                                CREATE TABLE file_spool_chunks (
                                                                    transfer_id TEXT NOT NULL REFERENCES file_spools(transfer_id) ON DELETE CASCADE,
                                                                    chunk_index INTEGER NOT NULL CHECK(chunk_index>=0 AND chunk_index<4370),
                                                                    ciphertext BLOB NOT NULL CHECK(length(ciphertext) BETWEEN 30 AND 245789),
                                                                    PRIMARY KEY(transfer_id,chunk_index)
                                                                )
                                                                """);
                                statement.execute(
                                                """
                                                                CREATE INDEX idx_file_spools_expiry ON file_spools(direction,state,exported_at,completed_at)
                                                                """);

                                statement.execute(
                                                """
                                                                CREATE TABLE file_shard_imports (
                                                                    reservation_id TEXT PRIMARY KEY,
                                                                    transfer_id TEXT NOT NULL REFERENCES file_spools(transfer_id) ON DELETE CASCADE,
                                                                    relay_id TEXT NOT NULL,
                                                                    receipt BLOB NOT NULL CHECK(length(receipt)=416),
                                                                    retain_until INTEGER NOT NULL CHECK(retain_until>0)
                                                                )
                                                                """);
                                statement.execute(
                                                """
                                                                CREATE INDEX idx_file_shard_import_expiry ON file_shard_imports(retain_until)
                                                                """);

                                statement.execute(
                                                """
                                                                CREATE TABLE message_edits (
                                                                    message_id TEXT PRIMARY KEY REFERENCES messages(message_id) ON DELETE CASCADE,
                                                                    revision INTEGER NOT NULL CHECK (revision>0),
                                                                    local_payload BLOB NOT NULL CHECK (length(local_payload)>0)
                                                                )
                                                                """);

                                statement.execute(
                                                """
                                                                CREATE TABLE offline_placements (
                                                                    message_id TEXT PRIMARY KEY REFERENCES messages(message_id) ON DELETE CASCADE,
                                                                    relay_id TEXT NOT NULL,
                                                                    reservation_id TEXT NOT NULL UNIQUE,
                                                                    state TEXT NOT NULL CHECK (state IN ('UPLOADING','COMMITTING','STORED')),
                                                                    retry_after INTEGER NOT NULL
                                                                )
                                                                """);

                                statement.execute(
                                                """
                                                                CREATE TABLE offline_placement_history (
                                                                    reservation_id TEXT PRIMARY KEY,
                                                                    message_id TEXT NOT NULL REFERENCES messages(message_id) ON DELETE CASCADE,
                                                                    relay_id TEXT NOT NULL,
                                                                    expires_at INTEGER NOT NULL
                                                                )
                                                                """);
                                statement.execute("""
                                                CREATE INDEX idx_offline_placement_history_expiry
                                                ON offline_placement_history(expires_at)
                                                """);
                                statement.execute(
                                                """
                                                                CREATE TABLE offline_imports (
                                                                    relay_id TEXT NOT NULL,
                                                                    reservation_id TEXT NOT NULL,
                                                                    message_id TEXT NOT NULL REFERENCES messages(message_id) ON DELETE CASCADE,
                                                                    source_id TEXT NOT NULL,
                                                                    expires_at INTEGER NOT NULL,
                                                                    PRIMARY KEY (relay_id, reservation_id)
                                                                )
                                                                """);
                                statement.execute("""
                                                CREATE INDEX idx_offline_import_expiry ON offline_imports(expires_at)
                                                """);

                                statement.execute("""
                                                CREATE TABLE settings (
                                                    setting_key TEXT PRIMARY KEY,
                                                    setting_value TEXT NOT NULL
                                                )
                                                """);

                                statement.execute("""
                                                CREATE TABLE relay_reservations (
                                                    reservation_id TEXT PRIMARY KEY,
                                                    owner_id TEXT NOT NULL,
                                                    destination_id TEXT NOT NULL,
                                                    kind TEXT NOT NULL CHECK (kind IN ('MESSAGE', 'FILE')),
                                                    reserved_bytes INTEGER NOT NULL CHECK (reserved_bytes > 0),
                                                    stored_bytes INTEGER NOT NULL DEFAULT 0
                                                        CHECK (stored_bytes >= 0 AND stored_bytes <= reserved_bytes),
                                                    upload_deadline INTEGER NOT NULL,
                                                    expires_at INTEGER NOT NULL,
                                                    committed INTEGER NOT NULL DEFAULT 0 CHECK (committed IN (0, 1))
                                                )
                                                """);
                                statement.execute(
                                                """
                                                                CREATE TABLE relay_chunks (
                                                                    reservation_id TEXT NOT NULL REFERENCES relay_reservations(reservation_id)
                                                                        ON DELETE CASCADE,
                                                                    chunk_index INTEGER NOT NULL CHECK (chunk_index >= 0),
                                                                    ciphertext BLOB NOT NULL CHECK (length(ciphertext) > 0),
                                                                    PRIMARY KEY (reservation_id, chunk_index)
                                                                )
                                                                """);
                                statement.execute("""
                                                CREATE INDEX idx_relay_owner ON relay_reservations(owner_id)
                                                """);

                                statement.execute("""
                                                CREATE INDEX idx_relay_recipient
                                                ON relay_reservations(destination_id, committed, reservation_id)
                                                """);

                                statement.execute(
                                                """
                                                                CREATE TABLE relay_receipts (
                                                                    reservation_id TEXT PRIMARY KEY,
                                                                    relay_id TEXT NOT NULL,
                                                                    message_id TEXT NOT NULL,
                                                                    sender_id TEXT NOT NULL,
                                                                    recipient_id TEXT NOT NULL,
                                                                    recipient_key BLOB NOT NULL CHECK (length(recipient_key) BETWEEN 1 AND 256),
                                                                    signature BLOB NOT NULL CHECK (length(signature)=64),
                                                                    expires_at INTEGER NOT NULL
                                                                )
                                                                """);
                                statement.execute("""
                                                CREATE INDEX idx_relay_receipts_sender
                                                ON relay_receipts(sender_id, reservation_id)
                                                """);

                                statement.execute("""
                                                CREATE TABLE relay_file_receipts (
                                                    reservation_id TEXT PRIMARY KEY,
                                                    sender_id TEXT NOT NULL,
                                                    recipient_id TEXT NOT NULL,
                                                    receipt BLOB NOT NULL CHECK(length(receipt)=416),
                                                    expires_at INTEGER NOT NULL
                                                )
                                                """);
                                statement.execute(
                                                """
                                                                CREATE INDEX idx_relay_file_receipts_sender ON relay_file_receipts(sender_id,reservation_id)
                                                                """);
                                statement.execute(
                                                """
                                                                CREATE INDEX idx_relay_file_receipts_expiry ON relay_file_receipts(expires_at)
                                                                """);

                                statement.execute("""
                                                CREATE INDEX idx_read_receipt_pending
                                                ON messages(destination_id, read_receipt_pending)
                                                """);

                                statement.execute("""
                                                CREATE INDEX idx_messages_incoming
                                                ON messages(destination_id, source_id, unread)
                                                """);

                                statement.execute("""
                                                CREATE INDEX idx_messages_outbox
                                                ON messages(source_id, status, next_attempt_at)
                                                """);

                                statement.execute("""
                                                CREATE INDEX idx_messages_created_at
                                                ON messages(created_at)
                                                """);

                                statement.execute("""
                                                CREATE INDEX idx_peer_addresses_node_id
                                                ON peer_addresses(node_id)
                                                """);

                                statement.execute(
                                                """
                                                                CREATE TRIGGER retire_terminal_attachment
                                                                AFTER UPDATE OF state ON file_offers
                                                                WHEN NEW.delivered=0 AND NEW.state IN ('REJECTED','CANCELLED','EXPIRED')
                                                                    AND OLD.state<>NEW.state
                                                                    AND EXISTS (SELECT 1 FROM messages m WHERE m.message_id=NEW.transfer_id
                                                                        AND m.attachment_metadata IS NOT NULL)
                                                                BEGIN
                                                                    DELETE FROM file_spools WHERE transfer_id=NEW.transfer_id
                                                                        AND source_id=NEW.source_id AND destination_id=NEW.destination_id;
                                                                    UPDATE messages SET local_payload=NULL,encrypted_payload=X'',next_attempt_at=0
                                                                    WHERE message_id=NEW.transfer_id AND status IN ('RECEIVED','DELIVERED','READ','EXPIRED');
                                                                END
                                                                """);

                                statement.execute(
                                                """
                                                                CREATE TRIGGER retire_delivered_attachment_key
                                                                AFTER DELETE ON file_spools
                                                                WHEN EXISTS (SELECT 1 FROM file_offers f WHERE f.transfer_id=OLD.transfer_id AND f.delivered=1)
                                                                BEGIN
                                                                    UPDATE messages SET local_payload=NULL,encrypted_payload=X'',
                                                                        status=CASE WHEN status IN ('QUEUED','SENT') THEN 'DELIVERED' ELSE status END,
                                                                        next_attempt_at=0
                                                                    WHERE message_id=OLD.transfer_id AND attachment_metadata IS NOT NULL
                                                                        AND status<>'DELETED';
                                                                END
                                                                """);

                                statement.execute(
                                                """
                                                                CREATE TRIGGER archive_file_attachment_state
                                                                BEFORE DELETE ON file_offers
                                                                WHEN OLD.state IN ('REJECTED','CANCELLED','EXPIRED')
                                                                BEGIN
                                                                    UPDATE messages SET attachment_terminal=OLD.state
                                                                    WHERE message_id=OLD.transfer_id AND attachment_metadata IS NOT NULL;
                                                                END
                                                                """);

                                statement.execute("""
                                                CREATE TRIGGER limit_peer_addresses
                                                AFTER INSERT ON peer_addresses
                                                BEGIN
                                                    DELETE FROM peer_addresses
                                                    WHERE node_id = NEW.node_id
                                                      AND id NOT IN (
                                                        SELECT id FROM peer_addresses
                                                        WHERE node_id = NEW.node_id
                                                        ORDER BY announced_at DESC, last_successful DESC, id DESC
                                                        LIMIT %d
                                                      );
                                                END
                                                """.formatted(NetworkLimits.MAX_ADDRESSES_PER_PEER));
                                statement.execute("PRAGMA application_id = " + APPLICATION_ID);
                                statement.execute("PRAGMA user_version = " + SCHEMA_VERSION);
                                connection.commit();
                        } catch (SQLException | RuntimeException exception) {
                                connection.rollback();
                                throw exception;
                        }
                }
        }

        public Path getDatabasePath() {
                return databasePath;
        }

}
