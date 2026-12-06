package io.github.q7nm.sencentra.storage.offline;

import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

public final class OfflinePlacementStorage {

    public enum State {

        UPLOADING, COMMITTING, STORED
    }

    public record Placement(String messageId, String relayId, String reservationId,
            State state, long retryAfter) {
    }

    private final DatabaseManager database;

    public OfflinePlacementStorage(DatabaseManager database) {
        this.database = Objects.requireNonNull(database);
    }

    public Optional<Placement> findActive(String messageId, long now) throws SQLException {
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT message_id, relay_id, reservation_id, state, retry_after
                        FROM offline_placements WHERE message_id=? AND retry_after>?
                        """)) {
            query.setString(1, messageId);
            query.setLong(2, now);
            try (var result = query.executeQuery()) {
                if (!result.next())
                    return Optional.empty();
                return Optional.<Placement>of(new Placement(result.getString("message_id"),
                        result.getString("relay_id"), result.getString("reservation_id"),
                        State.valueOf(result.getString("state")), result.getLong("retry_after")));
            }
        }
    }

    public boolean begin(String messageId, String sourceId, String destinationId,
            String relayId, String reservationId, long now, long retryAfter) throws SQLException {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement("""
                        INSERT INTO offline_placements(message_id, relay_id, reservation_id, state, retry_after)
                        SELECT message_id, ?, ?, 'UPLOADING', ? FROM messages
                        WHERE message_id=? AND source_id=? AND destination_id=?
                            AND status IN ('QUEUED','SENT')
                        ON CONFLICT(message_id) DO UPDATE SET
                            relay_id=excluded.relay_id, reservation_id=excluded.reservation_id,
                            state=excluded.state, retry_after=excluded.retry_after
                        WHERE offline_placements.retry_after<=?
                        """)) {
            statement.setString(1, relayId);
            statement.setString(2, reservationId);
            statement.setLong(3, retryAfter);
            statement.setString(4, messageId);
            statement.setString(5, sourceId);
            statement.setString(6, destinationId);
            statement.setLong(7, now);
            return statement.executeUpdate() == 1;
        }
    }

    public boolean transition(String messageId, String reservationId, State expected,
            State next, long retryAfter) throws SQLException {
        try (var connection = database.getConnection()) {
            connection.setAutoCommit(false);
            try {
                int updated;
                try (var statement = connection.prepareStatement("""
                        UPDATE offline_placements SET state=?, retry_after=?
                        WHERE message_id=? AND reservation_id=? AND state=?
                        """)) {
                    statement.setString(1, next.name());
                    statement.setLong(2, retryAfter);
                    statement.setString(3, messageId);
                    statement.setString(4, reservationId);
                    statement.setString(5, expected.name());
                    updated = statement.executeUpdate();
                }
                if (updated == 1 && next == State.COMMITTING) {
                    try (var insert = connection.prepareStatement("""
                            INSERT INTO offline_placement_history(reservation_id,message_id,relay_id,expires_at)
                            SELECT reservation_id,message_id,relay_id,?
                            FROM offline_placements WHERE message_id=? AND reservation_id=?
                            ON CONFLICT(reservation_id) DO NOTHING
                            """)) {
                        insert.setLong(1, retryAfter + RelayStorage.RECEIPT_RETENTION_MILLIS);
                        insert.setString(2, messageId);
                        insert.setString(3, reservationId);
                        insert.executeUpdate();
                    }
                }
                try (var cleanup = connection.prepareStatement(
                        "DELETE FROM offline_placement_history WHERE expires_at<=?")) {
                    cleanup.setLong(1, System.currentTimeMillis());
                    cleanup.executeUpdate();
                }
                connection.commit();
                return updated == 1;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public boolean clear(String messageId, String reservationId) throws SQLException {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement("""
                        DELETE FROM offline_placements WHERE message_id=? AND reservation_id=?
                        """)) {
            statement.setString(1, messageId);
            statement.setString(2, reservationId);
            return statement.executeUpdate() == 1;
        }
    }
}
