package io.github.q7nm.sencentra.storage.offline;

import io.github.q7nm.sencentra.storage.DatabaseManager;

import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

public final class OfflineImportStorage {

    private static final int MAX_IMPORTS = 8192;
    private final DatabaseManager database;

    public OfflineImportStorage(DatabaseManager database) {
        this.database = Objects.requireNonNull(database);
    }

    public record Imported(String messageId, String sourceId) {
    }

    public Optional<Imported> find(String relayId, String reservationId, long now) throws SQLException {
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT message_id, source_id FROM offline_imports
                        WHERE relay_id=? AND reservation_id=? AND expires_at>?
                        """)) {
            query.setString(1, relayId);
            query.setString(2, reservationId);
            query.setLong(3, now);
            try (var result = query.executeQuery()) {
                return result.next()
                        ? Optional.<Imported>of(new Imported(result.getString(1), result.getString(2)))
                        : Optional.empty();
            }
        }
    }

    public void remember(String relayId, String reservationId, String messageId,
            String sourceId, long expiresAt) throws SQLException {
        try (var connection = database.getConnection();
                var insert = connection.prepareStatement("""
                        INSERT INTO offline_imports(relay_id,reservation_id,message_id,source_id,expires_at)
                        SELECT ?,?,?,?,? WHERE (SELECT COUNT(*) FROM offline_imports)<?
                        ON CONFLICT(relay_id,reservation_id) DO NOTHING
                        """)) {
            insert.setString(1, relayId);
            insert.setString(2, reservationId);
            insert.setString(3, messageId);
            insert.setString(4, sourceId);
            insert.setLong(5, expiresAt);
            insert.setInt(6, MAX_IMPORTS);
            insert.executeUpdate();
        }
    }

    public void cleanupExpired(long now) throws SQLException {
        try (var connection = database.getConnection();
                var delete = connection.prepareStatement("DELETE FROM offline_imports WHERE expires_at<=?")) {
            delete.setLong(1, now);
            delete.executeUpdate();
        }
    }
}
