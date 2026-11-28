package io.github.q7nm.spark.storage;

import io.github.q7nm.spark.config.AppPaths;
import io.github.q7nm.spark.config.NetworkLimits;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

public class DatabaseManager {

    private static final String JDBC_PREFIX = "jdbc:sqlite:";

    private final Path databasePath;

    public DatabaseManager() {
        this.databasePath = AppPaths.getDatabasePath();
    }

    @Deprecated 
    public DatabaseManager(Path database) {
        this.databasePath = database;
    }

    public Connection getConnection() throws SQLException {

        Connection connection = DriverManager.getConnection(
                JDBC_PREFIX + databasePath.toAbsolutePath());

        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA busy_timeout = 5000");
        }

        return connection;
    }

    public void initialize() throws SQLException {

        try (Connection connection = getConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS peers (
                        node_id TEXT PRIMARY KEY,
                        public_key BLOB NOT NULL,
                        display_name TEXT,
                        nickname TEXT,
                        first_seen INTEGER NOT NULL,
                        last_seen INTEGER NOT NULL
                    )
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS offline_peer_keys (
                        node_id TEXT PRIMARY KEY REFERENCES peers(node_id) ON DELETE CASCADE,
                        identity_key BLOB NOT NULL CHECK (length(identity_key) BETWEEN 1 AND 256),
                        encryption_key BLOB NOT NULL CHECK (length(encryption_key)=32),
                        signature BLOB NOT NULL CHECK (length(signature)=64)
                    )
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS contacts (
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
                    CREATE TABLE IF NOT EXISTS peer_addresses (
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
                    CREATE TABLE IF NOT EXISTS neighbors (
                        node_id TEXT PRIMARY KEY,
                        host TEXT NOT NULL,
                        port INTEGER NOT NULL CHECK (port BETWEEN 1 AND 65535)
                    )
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS messages (
                        message_id TEXT PRIMARY KEY,
                        source_id TEXT NOT NULL,
                        destination_id TEXT NOT NULL,
                        encrypted_payload BLOB NOT NULL,
                        local_payload BLOB,
                        created_at INTEGER NOT NULL,
                        status TEXT NOT NULL,
                        next_attempt_at INTEGER NOT NULL DEFAULT 0,
                        unread INTEGER NOT NULL DEFAULT 0 CHECK (unread IN (0, 1))
                    )
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS offline_placements (
                        message_id TEXT PRIMARY KEY REFERENCES messages(message_id) ON DELETE CASCADE,
                        relay_id TEXT NOT NULL,
                        reservation_id TEXT NOT NULL UNIQUE,
                        state TEXT NOT NULL CHECK (state IN ('UPLOADING','COMMITTING','STORED')),
                        retry_after INTEGER NOT NULL
                    )
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS offline_placement_history (
                        reservation_id TEXT PRIMARY KEY,
                        message_id TEXT NOT NULL REFERENCES messages(message_id) ON DELETE CASCADE,
                        relay_id TEXT NOT NULL,
                        expires_at INTEGER NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE INDEX IF NOT EXISTS idx_offline_placement_history_expiry
                    ON offline_placement_history(expires_at)
                    """);
            statement.execute("""
                    INSERT INTO offline_placement_history(reservation_id,message_id,relay_id,expires_at)
                    SELECT reservation_id,message_id,relay_id,retry_after+604800000
                    FROM offline_placements WHERE state IN ('COMMITTING','STORED')
                        AND retry_after+604800000>CAST(strftime('%s','now') AS INTEGER)*1000
                    ON CONFLICT(reservation_id) DO NOTHING
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS offline_imports (
                        relay_id TEXT NOT NULL,
                        reservation_id TEXT NOT NULL,
                        message_id TEXT NOT NULL REFERENCES messages(message_id) ON DELETE CASCADE,
                        source_id TEXT NOT NULL,
                        expires_at INTEGER NOT NULL,
                        PRIMARY KEY (relay_id, reservation_id)
                    )
                    """);
            statement.execute("""
                    CREATE INDEX IF NOT EXISTS idx_offline_import_expiry ON offline_imports(expires_at)
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS settings (
                        setting_key TEXT PRIMARY KEY,
                        setting_value TEXT NOT NULL
                    )
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS relay_reservations (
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
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS relay_chunks (
                        reservation_id TEXT NOT NULL REFERENCES relay_reservations(reservation_id)
                            ON DELETE CASCADE,
                        chunk_index INTEGER NOT NULL CHECK (chunk_index >= 0),
                        ciphertext BLOB NOT NULL CHECK (length(ciphertext) > 0),
                        PRIMARY KEY (reservation_id, chunk_index)
                    )
                    """);
            statement.execute("""
                    CREATE INDEX IF NOT EXISTS idx_relay_owner ON relay_reservations(owner_id)
                    """);

            statement.execute("""
                    CREATE INDEX IF NOT EXISTS idx_relay_recipient
                    ON relay_reservations(destination_id, committed, reservation_id)
                    """);

            statement.execute("""
                    CREATE TABLE IF NOT EXISTS relay_receipts (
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
                    CREATE INDEX IF NOT EXISTS idx_relay_receipts_sender
                    ON relay_receipts(sender_id, reservation_id)
                    """);

            if (!hasColumn(connection, "peers", "nickname")) {
                statement.execute("ALTER TABLE peers ADD COLUMN nickname TEXT");
            }

            if (!hasColumn(connection, "peer_addresses", "announced_at")) {
                statement.execute(
                        "ALTER TABLE peer_addresses ADD COLUMN announced_at INTEGER NOT NULL DEFAULT 0");
            }

            if (!hasColumn(connection, "peer_addresses", "signature")) {
                statement.execute("ALTER TABLE peer_addresses ADD COLUMN signature BLOB");
            }

            if (!hasColumn(connection, "messages", "local_payload")) {
                statement.execute("ALTER TABLE messages ADD COLUMN local_payload BLOB");
            }

            if (!hasColumn(connection, "messages", "next_attempt_at")) {
                statement.execute("ALTER TABLE messages ADD COLUMN next_attempt_at INTEGER NOT NULL DEFAULT 0");
            }

            if (!hasColumn(connection, "messages", "unread")) {
                statement.execute("ALTER TABLE messages ADD COLUMN unread INTEGER NOT NULL DEFAULT 0 CHECK (unread IN (0, 1))");
            }

            if (!hasColumn(connection, "messages", "control")) {
                statement.execute("ALTER TABLE messages ADD COLUMN control INTEGER NOT NULL DEFAULT 0 CHECK (control IN (0, 1))");
            }

            if (!hasColumn(connection, "messages", "read_receipt_pending")) {
                statement.execute("ALTER TABLE messages ADD COLUMN read_receipt_pending INTEGER NOT NULL DEFAULT 0 CHECK (read_receipt_pending IN (0, 1))");
            }

            statement.execute("""
                    CREATE INDEX IF NOT EXISTS idx_read_receipt_pending
                    ON messages(destination_id, read_receipt_pending)
                    """);

            statement.execute("""
                    CREATE INDEX IF NOT EXISTS idx_messages_incoming
                    ON messages(destination_id, source_id, unread)
                    """);

            statement.execute("""
                    CREATE INDEX IF NOT EXISTS idx_messages_outbox
                    ON messages(source_id, status, next_attempt_at)
                    """);

            statement.execute("""
                    CREATE INDEX IF NOT EXISTS idx_messages_created_at
                    ON messages(created_at)
                    """);

            statement.execute("""
                    CREATE INDEX IF NOT EXISTS idx_peer_addresses_node_id
                    ON peer_addresses(node_id)
                    """);

            statement.execute("""
                    CREATE TRIGGER IF NOT EXISTS limit_peer_addresses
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
        }
    }

    public Path getDatabasePath() {
        return databasePath;
    }

    private boolean hasColumn(
            Connection connection,
            String table,
            String column) throws SQLException {

        try (Statement statement = connection.createStatement();
                var resultSet = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (resultSet.next()) {
                if (column.equalsIgnoreCase(resultSet.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }
}
