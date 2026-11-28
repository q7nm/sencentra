package io.github.q7nm.spark.files.storage;

import io.github.q7nm.spark.storage.DatabaseManager;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

public final class FileProgressStorage {

    private final DatabaseManager database;

    public record Progress(String transferId, String sourceId, String destinationId,
            int nextChunk, boolean delivered, boolean paused) {}

    public FileProgressStorage(DatabaseManager database) {
        this.database = Objects.requireNonNull(database);
    }

    public Optional<Progress> nextOutgoing(String localId, long now) throws SQLException {
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT transfer_id,source_id,destination_id,next_chunk,delivered,(source_paused OR destination_paused) FROM file_offers
                        WHERE source_id=? AND state='ACCEPTED' AND delivered=0 AND source_paused=0 AND destination_paused=0 AND next_attempt_at<=?
                        ORDER BY next_attempt_at,created_at,transfer_id LIMIT 1
                        """)) {
            query.setString(1, localId);
            query.setLong(2, now);
            try (var result = query.executeQuery()) {
                return result.next() ? Optional.of(map(result)) : Optional.empty();
            }
        }
    }

    public Optional<Progress> find(String transferId) throws SQLException {
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT transfer_id,source_id,destination_id,next_chunk,delivered,(source_paused OR destination_paused) FROM file_offers
                        WHERE transfer_id=? AND state='ACCEPTED'
                        """)) {
            query.setString(1, transferId);
            try (var result = query.executeQuery()) {
                return result.next() ? Optional.of(map(result)) : Optional.empty();
            }
        }
    }

    public boolean reserveAttempt(Progress progress, long now, long retryAt) throws SQLException {
        try (var connection = database.getConnection();
                var update = connection.prepareStatement("""
                        UPDATE file_offers SET next_attempt_at=?
                        WHERE transfer_id=? AND source_id=? AND state='ACCEPTED' AND delivered=0
                            AND next_chunk=? AND next_attempt_at<=? AND source_paused=0 AND destination_paused=0
                        """)) {
            update.setLong(1, retryAt);
            update.setString(2, progress.transferId());
            update.setString(3, progress.sourceId());
            update.setInt(4, progress.nextChunk());
            update.setLong(5, now);
            return update.executeUpdate() == 1;
        }
    }

    public boolean retryRejected(Progress progress, long expectedRetryAt, long retryAt) throws SQLException {
        if (retryAt >= expectedRetryAt) return false;
        try (var connection = database.getConnection();
                var update = connection.prepareStatement("""
                        UPDATE file_offers SET next_attempt_at=?
                        WHERE transfer_id=? AND source_id=? AND destination_id=?
                            AND state='ACCEPTED' AND delivered=0 AND next_chunk=? AND next_attempt_at=?
                        """)) {
            update.setLong(1, retryAt);
            update.setString(2, progress.transferId());
            update.setString(3, progress.sourceId());
            update.setString(4, progress.destinationId());
            update.setInt(5, progress.nextChunk());
            update.setLong(6, expectedRetryAt);
            return update.executeUpdate() == 1;
        }
    }

    public boolean acknowledge(String transferId, String localId, String peerId, int index, int chunkCount)
            throws SQLException {
        if (chunkCount < 0 || chunkCount > 4370 || index < -1 || index >= chunkCount) {
            throw new IllegalArgumentException("Invalid acknowledgement index");
        }
        try (var connection = database.getConnection();
                var update = connection.prepareStatement("""
                        UPDATE file_offers SET next_chunk=?, delivered=?,next_attempt_at=?,last_progress_at=?
                        WHERE transfer_id=? AND source_id=? AND destination_id=?
                            AND state='ACCEPTED' AND delivered=0 AND next_chunk=?
                        """)) {
            update.setInt(1, index == -1 ? chunkCount : index + 1);
            update.setInt(2, index == -1 ? 1 : 0);
            long now = System.currentTimeMillis();
            update.setLong(3, now);
            update.setLong(4, now);
            update.setString(5, transferId);
            update.setString(6, localId);
            update.setString(7, peerId);
            update.setInt(8, index == -1 ? chunkCount : index);
            return update.executeUpdate() == 1;
        }
    }

    public boolean completeIncoming(String transferId, String localId, String peerId, int chunkCount)
            throws SQLException {
        try (var connection = database.getConnection();
                var update = connection.prepareStatement("""
                        UPDATE file_offers SET next_chunk=?,delivered=1
                        WHERE transfer_id=? AND source_id=? AND destination_id=?
                            AND state='ACCEPTED' AND delivered=0
                        """)) {
            update.setInt(1, chunkCount);
            update.setString(2, transferId);
            update.setString(3, peerId);
            update.setString(4, localId);
            return update.executeUpdate() == 1;
        }
    }

    private Progress map(java.sql.ResultSet result) throws SQLException {
        return new Progress(result.getString(1), result.getString(2), result.getString(3),
                result.getInt(4), result.getInt(5) != 0, result.getInt(6) != 0);
    }
}
