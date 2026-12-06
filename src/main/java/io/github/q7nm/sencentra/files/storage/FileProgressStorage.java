package io.github.q7nm.sencentra.files.storage;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SQLiteOperationEvent;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Connection;
import java.util.Objects;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class FileProgressStorage {

    private final DatabaseManager database;
    public static final int DIRECT_WINDOW = 4;

    public record Progress(String transferId, String sourceId, String destinationId,
            int nextChunk, boolean delivered, boolean paused) {
    }

    public FileProgressStorage(DatabaseManager database) {
        this.database = Objects.requireNonNull(database);
    }

    public List<String> offlineCandidates(String localId, String afterId, boolean incoming) throws SQLException {
        var event = SQLiteOperationEvent.start("FileProgressStorage.offlineCandidates");
        try {
            String direction = incoming ? "IN" : "OUT";
            String role = incoming ? "f.destination_id" : "f.source_id";
            String condition = incoming ? "s.stored_bytes=s.reserved_bytes" : "s.state='COMPLETE'";
            String sql = """
                    SELECT f.transfer_id FROM file_offers f JOIN file_spools s ON s.transfer_id=f.transfer_id
                    WHERE f.state='ACCEPTED' AND f.delivered=0 AND f.source_paused=0 AND f.destination_paused=0
                        AND s.direction=? AND f.source_id=s.source_id AND f.destination_id=s.destination_id
                        AND f.transfer_id>? AND
                    """ + role + "=? AND " + condition + " ORDER BY f.transfer_id LIMIT 64";
            try (var connection = database.getConnection(); var query = connection.prepareStatement(sql)) {
                query.setString(1, direction);
                query.setString(2, afterId == null ? "" : afterId);
                query.setString(3, localId);
                var ids = new ArrayList<String>();
                try (var rows = query.executeQuery()) {
                    while (rows.next())
                        ids.add(rows.getString(1));
                }
                return List.copyOf(ids);
            }
        } finally {
            event.commit();
        }
    }

    public Optional<Progress> nextOutgoing(String localId, long now) throws SQLException {
        var event = SQLiteOperationEvent.start("FileProgressStorage.nextOutgoing");
        try {
            try (var connection = database.getConnection();
                    var query = connection.prepareStatement(
                            """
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
        } finally {
            event.commit();
        }
    }

    public Optional<Progress> find(String transferId) throws SQLException {
        var event = SQLiteOperationEvent.start("FileProgressStorage.find");
        try {
            try (var connection = database.getConnection();
                    var query = connection.prepareStatement(
                            """
                                    SELECT transfer_id,source_id,destination_id,next_chunk,delivered,(source_paused OR destination_paused) FROM file_offers
                                    WHERE transfer_id=? AND state='ACCEPTED'
                                    """)) {
                query.setString(1, transferId);
                try (var result = query.executeQuery()) {
                    return result.next() ? Optional.of(map(result)) : Optional.empty();
                }
            }
        } finally {
            event.commit();
        }
    }

    public boolean reserveAttempt(Progress progress, long now, long retryAt) throws SQLException {
        var event = SQLiteOperationEvent.start("FileProgressStorage.reserveAttempt");
        try {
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
        } finally {
            event.commit();
        }
    }

    public boolean retryRejected(Progress progress, long expectedRetryAt, long retryAt) throws SQLException {
        var event = SQLiteOperationEvent.start("FileProgressStorage.retryRejected");
        try {
            if (retryAt >= expectedRetryAt)
                return false;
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
        } finally {
            event.commit();
        }
    }

    public boolean acknowledge(String transferId, String localId, String peerId, int index, int chunkCount)
            throws SQLException {
        var event = SQLiteOperationEvent.start("FileProgressStorage.acknowledge");
        try {
            if (chunkCount < 0 || chunkCount > 4370 || index < -1 || index >= chunkCount)
                throw new IllegalArgumentException("Invalid acknowledgement index");
            try (var connection = database.getConnection(); var transaction = connection.createStatement()) {
                SQLiteOperationEvent.beginImmediate(transaction);
                try {
                    int expected = index == -1 ? chunkCount : index;
                    int next = index == -1 ? chunkCount : contiguousEnd(connection, transferId, index + 1, chunkCount);
                    boolean changed;
                    try (var update = connection.prepareStatement("""
                            UPDATE file_offers SET next_chunk=?,delivered=?,next_attempt_at=?,last_progress_at=?
                            WHERE transfer_id=? AND source_id=? AND destination_id=?
                                AND state='ACCEPTED' AND delivered=0 AND next_chunk=?
                            """)) {
                        long now = System.currentTimeMillis();
                        update.setInt(1, next);
                        update.setInt(2, index == -1 ? 1 : 0);
                        update.setLong(3, now);
                        update.setLong(4, now);
                        update.setString(5, transferId);
                        update.setString(6, localId);
                        update.setString(7, peerId);
                        update.setInt(8, expected);
                        changed = update.executeUpdate() == 1;
                    }
                    if (changed)
                        discardPrefix(connection, transferId, next);
                    transaction.execute("COMMIT");
                    return changed;
                } catch (SQLException | RuntimeException exception) {
                    try {
                        transaction.execute("ROLLBACK");
                    } catch (SQLException rollback) {
                        exception.addSuppressed(rollback);
                    }
                    throw exception;
                }
            }
        } finally {
            event.commit();
        }
    }

    public static int directWindowEnd(int prefix, int count) {
        if (prefix < 0 || count < prefix || count > 4370)
            throw new IllegalArgumentException("Invalid window");
        return Math.min(count, (prefix / DIRECT_WINDOW + 1) * DIRECT_WINDOW);
    }

    public enum WindowChunkState {

        INACTIVE, CONFIRMED, PENDING
    }

    public WindowChunkState windowChunkState(Progress progress, long retryAt, int index) throws SQLException {
        if (index < 0 || index >= 4370)
            throw new IllegalArgumentException("Invalid window chunk index");
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT next_chunk, EXISTS(SELECT 1 FROM file_chunk_confirmations c
                            WHERE c.transfer_id=file_offers.transfer_id AND c.chunk_index=?)
                        FROM file_offers
                        WHERE transfer_id=? AND source_id=? AND destination_id=?
                            AND state='ACCEPTED' AND delivered=0 AND source_paused=0 AND destination_paused=0
                            AND next_attempt_at=?
                        """)) {
            query.setInt(1, index);
            query.setString(2, progress.transferId());
            query.setString(3, progress.sourceId());
            query.setString(4, progress.destinationId());
            query.setLong(5, retryAt);
            try (var rows = query.executeQuery()) {
                if (!rows.next())
                    return WindowChunkState.INACTIVE;
                int prefix = rows.getInt(1);
                if (index < prefix || rows.getBoolean(2))
                    return WindowChunkState.CONFIRMED;
                return prefix / DIRECT_WINDOW == index / DIRECT_WINDOW
                        ? WindowChunkState.PENDING : WindowChunkState.INACTIVE;
            }
        }
    }

    public boolean acknowledgeDirect(String transferId, String localId, String peerId, int index, int chunkCount)
            throws SQLException {
        return acknowledgeWindow(transferId, localId, peerId, index, chunkCount,
                "FileProgressStorage.acknowledgeDirect");
    }

    public boolean acknowledgeRelayed(String transferId, String localId, String peerId, int index, int chunkCount)
            throws SQLException {
        return acknowledgeWindow(transferId, localId, peerId, index, chunkCount,
                "FileProgressStorage.acknowledgeRelayed");
    }

    private boolean acknowledgeWindow(String transferId, String localId, String peerId, int index, int chunkCount,
            String operation) throws SQLException {
        var event = SQLiteOperationEvent.start(operation);
        try {
            if (index == -1)
                return acknowledge(transferId, localId, peerId, index, chunkCount);
            if (chunkCount < 0 || chunkCount > 4370 || index < 0 || index >= chunkCount)
                throw new IllegalArgumentException("Invalid acknowledgement index");
            try (var connection = database.getConnection(); var transaction = connection.createStatement()) {
                SQLiteOperationEvent.beginImmediate(transaction);
                try {
                    int prefix;
                    try (var query = connection.prepareStatement("""
                            SELECT next_chunk FROM file_offers
                            WHERE transfer_id=? AND source_id=? AND destination_id=? AND state='ACCEPTED' AND delivered=0
                            """)) {
                        query.setString(1, transferId);
                        query.setString(2, localId);
                        query.setString(3, peerId);
                        try (var rows = query.executeQuery()) {
                            if (!rows.next()) {
                                transaction.execute("ROLLBACK");
                                return false;
                            }
                            prefix = rows.getInt(1);
                        }
                    }
                    int end = directWindowEnd(prefix, chunkCount);
                    if (index < prefix || index >= end) {
                        transaction.execute("ROLLBACK");
                        return false;
                    }
                    try (var insert = connection.prepareStatement("""
                            INSERT INTO file_chunk_confirmations(transfer_id,chunk_index) VALUES(?,?)
                            ON CONFLICT(transfer_id,chunk_index) DO NOTHING
                            """)) {
                        insert.setString(1, transferId);
                        insert.setInt(2, index);
                        if (insert.executeUpdate() == 0) {
                            transaction.execute("ROLLBACK");
                            return false;
                        }
                    }
                    int next = contiguousEnd(connection, transferId, prefix, chunkCount);
                    try (var update = connection.prepareStatement("""
                            UPDATE file_offers SET next_chunk=?,last_progress_at=?,
                                next_attempt_at=CASE WHEN ?>=? THEN 0 ELSE next_attempt_at END
                            WHERE transfer_id=? AND source_id=? AND destination_id=? AND state='ACCEPTED' AND delivered=0
                            """)) {
                        update.setInt(1, next);
                        update.setLong(2, System.currentTimeMillis());
                        update.setInt(3, next);
                        update.setInt(4, end);
                        update.setString(5, transferId);
                        update.setString(6, localId);
                        update.setString(7, peerId);
                        if (update.executeUpdate() != 1)
                            throw new SQLException("File window changed");
                    }
                    discardPrefix(connection, transferId, next);
                    transaction.execute("COMMIT");
                    return true;
                } catch (SQLException | RuntimeException exception) {
                    try {
                        transaction.execute("ROLLBACK");
                    } catch (SQLException rollback) {
                        exception.addSuppressed(rollback);
                    }
                    throw exception;
                }
            }
        } finally {
            event.commit();
        }
    }

    public static int contiguousEnd(Connection connection, String transferId, int first, int chunkCount)
            throws SQLException {
        int next = first;
        try (var query = connection.prepareStatement("""
                SELECT chunk_index FROM file_chunk_confirmations WHERE transfer_id=? AND chunk_index>=?
                ORDER BY chunk_index
                """)) {
            query.setString(1, transferId);
            query.setInt(2, first);
            try (var rows = query.executeQuery()) {
                while (rows.next() && next < chunkCount) {
                    if (rows.getInt(1) != next)
                        break;
                    next++;
                }
            }
        }
        return next;
    }

    public static void discardPrefix(Connection connection, String transferId, int next) throws SQLException {
        try (var delete = connection.prepareStatement("""
                DELETE FROM file_chunk_confirmations WHERE transfer_id=? AND chunk_index<?
                """)) {
            delete.setString(1, transferId);
            delete.setInt(2, next);
            delete.executeUpdate();
        }
    }

    public long confirmedBytes(FileManifest manifest) throws SQLException {
        var event = SQLiteOperationEvent.start("FileProgressStorage.confirmedBytes");
        try {
            try (var connection = database.getConnection(); var query = connection.prepareStatement("""
                    SELECT f.next_chunk,c.chunk_index FROM file_offers f
                    LEFT JOIN file_chunk_confirmations c ON c.transfer_id=f.transfer_id AND c.chunk_index>=f.next_chunk
                    WHERE f.transfer_id=? AND f.source_id=? AND f.destination_id=? AND f.state='ACCEPTED'
                    """)) {
                query.setString(1, manifest.transferId());
                query.setString(2, manifest.sourceId());
                query.setString(3, manifest.destinationId());
                try (var rows = query.executeQuery()) {
                    if (!rows.next())
                        throw new SQLException("Unknown accepted file");
                    int prefix = rows.getInt(1);
                    if (prefix > manifest.chunkCount())
                        throw new SQLException("Invalid file progress");
                    long bytes = Math.min(manifest.size(), (long) prefix
                            * FileManifest.CHUNK_BYTES);
                    do {
                        int index = rows.getInt(2);
                        if (!rows.wasNull())
                            bytes += manifest.plaintextBytes(index);
                    } while (rows.next());
                    return bytes;
                }
            }
        } finally {
            event.commit();
        }
    }

    public boolean completeIncoming(String transferId, String localId, String peerId, int chunkCount)
            throws SQLException {
        var event = SQLiteOperationEvent.start("FileProgressStorage.completeIncoming");
        try {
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
        } finally {
            event.commit();
        }
    }

    private Progress map(ResultSet result) throws SQLException {
        return new Progress(result.getString(1), result.getString(2), result.getString(3),
                result.getInt(4), result.getInt(5) != 0, result.getInt(6) != 0);
    }
}
