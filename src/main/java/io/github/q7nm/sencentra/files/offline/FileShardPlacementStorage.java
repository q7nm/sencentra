package io.github.q7nm.sencentra.files.offline;

import io.github.q7nm.sencentra.files.shard.FileShardHeader;
import io.github.q7nm.sencentra.files.shard.FileShardReceipt;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.storage.FileProgressStorage;
import io.github.q7nm.sencentra.storage.DatabaseManager;

public final class FileShardPlacementStorage {

    public static final int MAX_ROWS = 32768;
    public static final int MAX_PER_TRANSFER = 17480;
    public static final long CLOCK_MARGIN = TimeUnit.MINUTES.toMillis(5);
    public static final long UPLOAD_WINDOW = TimeUnit.MINUTES.toMillis(5);
    public static final long RECEIPT_HISTORY = TimeUnit.DAYS.toMillis(7);

    public enum State {

        UPLOADING, COMMITTING, STORED
    }

    public record Placement(FileShardHeader header, State state, long retryAfter) {

        public Placement {
            Objects.requireNonNull(header);
            Objects.requireNonNull(state);
            if (retryAfter <= header.createdAt() || retryAfter > header.expiresAt() + CLOCK_MARGIN)
                throw new IllegalArgumentException("Invalid placement lifetime");
        }
    }

    private final DatabaseManager database;

    public FileShardPlacementStorage(DatabaseManager database) {
        this.database = Objects.requireNonNull(database);
    }

    public List<Placement> active(String transferId, long now) throws SQLException, IOException {
        try (var connection = database.getConnection()) {
            return active(connection, transferId, now);
        }
    }

    private List<Placement> active(Connection connection, String transferId, long now)
            throws SQLException, IOException {
        try (var query = connection.prepareStatement("""
                SELECT header,state,retry_after FROM file_shard_placements
                WHERE transfer_id=? AND retry_after>? ORDER BY reservation_id
                """)) {
            query.setString(1, transferId);
            query.setLong(2, now);
            var rows = new ArrayList<Placement>();
            try (var result = query.executeQuery()) {
                while (result.next())
                    rows.add(map(result));
            }
            return List.copyOf(rows);
        }
    }

    public Optional<Placement> find(String reservationId) throws SQLException, IOException {
        try (var connection = database.getConnection(); var query = connection.prepareStatement("""
                        SELECT header,state,retry_after FROM file_shard_placements WHERE reservation_id=?
                        """)) {
            query.setString(1, reservationId);
            try (var result = query.executeQuery()) {
                return result.next() ? Optional.of(map(result)) : Optional.empty();
            }
        }
    }

    public BitSet confirmed(FileManifest manifest) throws SQLException {
        try (var connection = database.getConnection()) {
            return confirmed(connection, manifest);
        }
    }

    private BitSet confirmed(Connection connection, FileManifest manifest) throws SQLException {
        var result = new BitSet(manifest.chunkCount());
        try (var query = connection.prepareStatement("""
                SELECT next_chunk FROM file_offers WHERE transfer_id=? AND source_id=? AND destination_id=?
                """)) {
            query.setString(1, manifest.transferId());
            query.setString(2, manifest.sourceId());
            query.setString(3, manifest.destinationId());
            try (var row = query.executeQuery()) {
                if (!row.next())
                    throw new SQLException("Unknown file transfer");
                int prefix = row.getInt(1);
                if (prefix > manifest.chunkCount())
                    throw new SQLException("Invalid confirmed prefix");
                result.set(0, prefix);
            }
        }
        try (var query = connection.prepareStatement("""
                SELECT chunk_index FROM file_chunk_confirmations WHERE transfer_id=?
                """)) {
            query.setString(1, manifest.transferId());
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    int index = rows.getInt(1);
                    if (index >= manifest.chunkCount())
                        throw new SQLException("Invalid confirmed chunk");
                    result.set(index);
                }
            }
        }
        return result;
    }

    public boolean begin(FileManifest manifest, FileShardHeader header, long now)
            throws SQLException, IOException, GeneralSecurityException {
        header.verifyFor(manifest, header.relayId(), header.reservationId(), now);
        if (header.expiresAt() - now < FileShardPlanner.MIN_RETENTION)
            return false;
        long retryAfter = Math.min(header.expiresAt(), now + UPLOAD_WINDOW) + CLOCK_MARGIN;
        try (var connection = database.getConnection(); var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                boolean accepted = eligible(connection, header) && withinLimit(connection, manifest.transferId())
                        && mayPlace(manifest, header, confirmed(connection, manifest),
                                active(connection, manifest.transferId(), now), now);
                if (accepted) {
                    try (var insert = connection.prepareStatement("""
                            INSERT OR IGNORE INTO file_shard_placements(reservation_id,transfer_id,relay_id,
                                header,state,retry_after,retain_until)
                            VALUES(?,?,?,?,'UPLOADING',?,?)
                            """)) {
                        insert.setString(1, header.reservationId());
                        insert.setString(2, header.transferId());
                        insert.setString(3, header.relayId());
                        insert.setBytes(4, header.encode());
                        insert.setLong(5, retryAfter);
                        insert.setLong(6, header.expiresAt() + CLOCK_MARGIN + RECEIPT_HISTORY);
                        accepted = insert.executeUpdate() == 1;
                    }
                }
                transaction.execute("COMMIT");
                return accepted;
            } catch (SQLException | IOException | RuntimeException exception) {
                try {
                    transaction.execute("ROLLBACK");
                } catch (SQLException rollback) {
                    exception.addSuppressed(rollback);
                }
                throw exception;
            }
        }
    }

    private boolean eligible(Connection connection, FileShardHeader header) throws SQLException {
        return eligible(connection, header.transferId(), header.sourceId(), header.destinationId());
    }

    public boolean eligible(FileManifest manifest) throws SQLException {
        try (var connection = database.getConnection()) {
            return eligible(connection, manifest.transferId(), manifest.sourceId(), manifest.destinationId());
        }
    }

    private boolean eligible(Connection connection, String transferId, String sourceId, String destinationId)
            throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT 1 FROM file_offers WHERE transfer_id=? AND source_id=? AND destination_id=?
                    AND state='ACCEPTED' AND delivered=0 AND source_paused=0 AND destination_paused=0
                """)) {
            query.setString(1, transferId);
            query.setString(2, sourceId);
            query.setString(3, destinationId);
            try (var result = query.executeQuery()) {
                return result.next();
            }
        }
    }

    public boolean eligible(FileShardHeader header) throws SQLException {
        try (var connection = database.getConnection()) {
            return eligible(connection, header);
        }
    }

    private boolean withinLimit(Connection connection, String transferId) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT COUNT(*),COALESCE(SUM(CASE WHEN transfer_id=? THEN 1 ELSE 0 END),0)
                FROM file_shard_placements
                """)) {
            query.setString(1, transferId);
            try (var result = query.executeQuery()) {
                result.next();
                return result.getInt(1) < MAX_ROWS && result.getInt(2) < MAX_PER_TRANSFER;
            }
        }
    }

    private boolean mayPlace(FileManifest manifest, FileShardHeader header, BitSet confirmed, List<Placement> active,
            long now) {
        int[] occupied = new int[manifest.chunkCount()];
        var covered = (BitSet) confirmed.clone();
        for (var placement : active) {
            var current = placement.header();
            if (current.range().fileBytes() != manifest.size() || !current.sourceId().equals(manifest.sourceId())
                    || !current.destinationId().equals(manifest.destinationId()))
                throw new IllegalStateException("Inconsistent stored shard");
            for (int i = current.range().firstChunk(); i < current.range().endExclusive(); i++) {
                occupied[i]++;
                if (current.relayId().equals(header.relayId()) && i >= header.range().firstChunk()
                        && i < header.range().endExclusive())
                    return false;
                if (placement.state() == State.STORED && current.expiresAt() > now)
                    covered.set(i);
            }
        }
        int target = covered.cardinality() == manifest.chunkCount() ? 1 : 0;
        for (int i = header.range().firstChunk(); i < header.range().endExclusive(); i++) {
            if (confirmed.get(i) || occupied[i] != target)
                return false;
        }
        return true;
    }

    public boolean markCommitting(String reservationId, long now) throws SQLException {
        try (var connection = database.getConnection(); var update = connection.prepareStatement("""
                UPDATE file_shard_placements SET state='COMMITTING', retry_after=retain_until-?
                WHERE reservation_id=? AND state='UPLOADING' AND retry_after>?
                    AND retain_until-?-?>?
                    AND EXISTS (SELECT 1 FROM file_offers f WHERE f.transfer_id=file_shard_placements.transfer_id
                        AND f.state='ACCEPTED' AND f.delivered=0 AND f.source_paused=0 AND f.destination_paused=0)
                """)) {
            update.setLong(1, RECEIPT_HISTORY);
            update.setString(2, reservationId);
            update.setLong(3, now);
            update.setLong(4, RECEIPT_HISTORY);
            update.setLong(5, CLOCK_MARGIN);
            update.setLong(6, now);
            return update.executeUpdate() == 1;
        }
    }

    public boolean markStored(String reservationId) throws SQLException {
        try (var connection = database.getConnection(); var update = connection.prepareStatement("""
                UPDATE file_shard_placements SET state='STORED'
                WHERE reservation_id=? AND state='COMMITTING'
                """)) {
            update.setString(1, reservationId);
            return update.executeUpdate() == 1;
        }
    }

    public boolean forgetUncommitted(String reservationId) throws SQLException {
        try (var connection = database.getConnection(); var delete = connection.prepareStatement("""
                DELETE FROM file_shard_placements WHERE reservation_id=? AND state='UPLOADING'
                """)) {
            delete.setString(1, reservationId);
            return delete.executeUpdate() == 1;
        }
    }

    public boolean acceptReceipt(String localId, String relayId, FileManifest manifest, FileShardReceipt receipt,
            long now) throws SQLException, IOException, GeneralSecurityException {
        var header = receipt.header();
        receipt.verify();
        if (!localId.equals(header.sourceId()) || !relayId.equals(header.relayId())
                || !manifest.transferId().equals(header.transferId()) || !manifest.sourceId().equals(localId)
                || !manifest.destinationId().equals(header.destinationId())
                || manifest.size() != header.range().fileBytes())
            throw new GeneralSecurityException("File receipt context mismatch");
        try (var connection = database.getConnection(); var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                try (var query = connection.prepareStatement("""
                        SELECT header FROM file_shard_placements WHERE reservation_id=?
                            AND transfer_id=? AND relay_id=? AND state IN ('COMMITTING','STORED') AND retain_until>?
                        """)) {
                    query.setString(1, header.reservationId());
                    query.setString(2, header.transferId());
                    query.setString(3, relayId);
                    query.setLong(4, now);
                    try (var row = query.executeQuery()) {
                        if (!row.next()) {
                            transaction.execute("COMMIT");
                            return false;
                        }
                        if (!MessageDigest.isEqual(row.getBytes(1), header.encode()))
                            throw new GeneralSecurityException("Receipt does not match placement");
                    }
                }
                int prefix;
                try (var query = connection.prepareStatement("""
                        SELECT next_chunk FROM file_offers WHERE transfer_id=? AND source_id=? AND destination_id=?
                            AND state='ACCEPTED' AND delivered=0
                        """)) {
                    query.setString(1, header.transferId());
                    query.setString(2, localId);
                    query.setString(3, header.destinationId());
                    try (var row = query.executeQuery()) {
                        if (!row.next()) {
                            transaction.execute("COMMIT");
                            return false;
                        }
                        prefix = row.getInt(1);
                    }
                }
                if (prefix > manifest.chunkCount())
                    throw new SQLException("Invalid file progress");
                int inserted = 0;
                try (var insert = connection.prepareStatement("""
                        INSERT OR IGNORE INTO file_chunk_confirmations(transfer_id,chunk_index) VALUES(?,?)
                        """)) {
                    for (int i = Math.max(prefix, header.range().firstChunk()); i < header.range()
                            .endExclusive(); i++) {
                        insert.setString(1, header.transferId());
                        insert.setInt(2, i);
                        inserted += insert.executeUpdate();
                    }
                }
                if (inserted > 0) {
                    int next = FileProgressStorage.contiguousEnd(connection, header.transferId(), prefix,
                            manifest.chunkCount());
                    try (var update = connection.prepareStatement("""
                            UPDATE file_offers SET next_chunk=?,last_progress_at=?,
                                next_attempt_at=CASE WHEN next_chunk<>? THEN ? ELSE next_attempt_at END
                            WHERE transfer_id=? AND state='ACCEPTED' AND delivered=0
                            """)) {
                        update.setInt(1, next);
                        update.setLong(2, now);
                        update.setInt(3, next);
                        update.setLong(4, now);
                        update.setString(5, header.transferId());
                        if (update.executeUpdate() != 1)
                            throw new SQLException("File progress changed");
                    }
                    FileProgressStorage.discardPrefix(connection, header.transferId(), next);
                }
                transaction.execute("COMMIT");
                return inserted > 0;
            } catch (SQLException | GeneralSecurityException | RuntimeException exception) {
                try {
                    transaction.execute("ROLLBACK");
                } catch (SQLException rollback) {
                    exception.addSuppressed(rollback);
                }
                throw exception;
            }
        }
    }

    public int cleanup(long now) throws SQLException {
        try (var connection = database.getConnection(); var delete = connection.prepareStatement("""
                DELETE FROM file_shard_placements WHERE reservation_id IN (
                    SELECT reservation_id FROM file_shard_placements
                    WHERE retain_until<=? ORDER BY retain_until,reservation_id LIMIT 256
                )
                """)) {
            delete.setLong(1, now);
            return delete.executeUpdate();
        }
    }

    private Placement map(ResultSet result) throws SQLException, IOException {
        return new Placement(FileShardHeader.decode(result.getBytes(1)), State.valueOf(result.getString(2)),
                result.getLong(3));
    }
}
