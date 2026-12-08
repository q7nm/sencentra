package io.github.q7nm.sencentra.files.offline;

import io.github.q7nm.sencentra.files.shard.FileShardHeader;
import io.github.q7nm.sencentra.files.shard.FileShardReceipt;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

import io.github.q7nm.sencentra.storage.DatabaseManager;

public final class FileShardImportStorage {

    private static final int MAX_ROWS = 32768;
    private static final int MAX_PER_TRANSFER = 17480;
    private final DatabaseManager database;

    public FileShardImportStorage(DatabaseManager database) {
        this.database = Objects.requireNonNull(database);
    }

    public boolean eligible(FileShardHeader h) throws SQLException {
        try (var connection = database.getConnection()) {
            return eligible(connection, h);
        }
    }

    private boolean eligible(Connection connection, FileShardHeader h) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT 1 FROM file_offers f JOIN file_spools s ON s.transfer_id=f.transfer_id
                WHERE f.transfer_id=? AND f.source_id=? AND f.destination_id=? AND f.state='ACCEPTED'
                    AND (f.delivered=1 OR (f.source_paused=0 AND f.destination_paused=0))
                    AND s.direction='IN' AND s.source_id=f.source_id AND s.destination_id=f.destination_id
                """)) {
            query.setString(1, h.transferId());
            query.setString(2, h.sourceId());
            query.setString(3, h.destinationId());
            try (var row = query.executeQuery()) {
                return row.next();
            }
        }
    }

    public Optional<FileShardReceipt> find(String reservationId, long now) throws SQLException, IOException {
        try (var connection = database.getConnection(); var query = connection.prepareStatement("""
                SELECT receipt FROM file_shard_imports WHERE reservation_id=? AND retain_until>?
                """)) {
            query.setString(1, reservationId);
            query.setLong(2, now);
            try (var row = query.executeQuery()) {
                return row.next() ? Optional.of(FileShardReceipt.decode(row.getBytes(1))) : Optional.empty();
            }
        }
    }

    public boolean remember(FileShardReceipt receipt, long now) throws SQLException, GeneralSecurityException {
        receipt.verify();
        var h = receipt.header();
        if (h.expiresAt() <= now)
            return false;
        try (var connection = database.getConnection(); var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                boolean accepted = eligible(connection, h) && hasRange(connection, h);
                if (accepted) {
                    try (var query = connection.prepareStatement("""
                            SELECT receipt FROM file_shard_imports WHERE reservation_id=?
                            """)) {
                        query.setString(1, h.reservationId());
                        try (var row = query.executeQuery()) {
                            if (row.next()) {
                                boolean same = MessageDigest.isEqual(row.getBytes(1), receipt.encode());
                                transaction.execute("COMMIT");
                                return same;
                            }
                        }
                    }
                    try (var insert = connection.prepareStatement("""
                            INSERT INTO file_shard_imports(reservation_id,transfer_id,relay_id,receipt,retain_until)
                            SELECT ?,?,?,?,? WHERE (SELECT COUNT(*) FROM file_shard_imports)<?
                                AND (SELECT COUNT(*) FROM file_shard_imports WHERE transfer_id=?)<?
                            """)) {
                        insert.setString(1, h.reservationId());
                        insert.setString(2, h.transferId());
                        insert.setString(3, h.relayId());
                        insert.setBytes(4, receipt.encode());
                        insert.setLong(5, h.expiresAt() + FileShardPlacementStorage.CLOCK_MARGIN);
                        insert.setInt(6, MAX_ROWS);
                        insert.setString(7, h.transferId());
                        insert.setInt(8, MAX_PER_TRANSFER);
                        accepted = insert.executeUpdate() == 1;
                    }
                }
                transaction.execute("COMMIT");
                return accepted;
            } catch (SQLException | RuntimeException exception) {
                try {
                    transaction.execute("ROLLBACK");
                } catch (SQLException rollback) {
                    exception.addSuppressed(rollback);
                }
                throw exception;
            }
        }
    }

    public boolean canSubmit(FileShardReceipt receipt, long now) throws SQLException {
        var h = receipt.header();
        try (var connection = database.getConnection(); var query = connection.prepareStatement("""
                SELECT 1 FROM file_shard_imports WHERE reservation_id=? AND receipt=? AND retain_until>?
                """)) {
            query.setString(1, h.reservationId());
            query.setBytes(2, receipt.encode());
            query.setLong(3, now);
            try (var row = query.executeQuery()) {
                return row.next() && eligible(connection, h) && hasRange(connection, h);
            }
        }
    }

    private boolean hasRange(Connection connection, FileShardHeader h) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT COUNT(*) FROM file_spool_chunks WHERE transfer_id=? AND chunk_index>=? AND chunk_index<?
                """)) {
            query.setString(1, h.transferId());
            query.setInt(2, h.range().firstChunk());
            query.setInt(3, h.range().endExclusive());
            try (var row = query.executeQuery()) {
                return row.next() && row.getInt(1) == h.range().chunkCount();
            }
        }
    }

    public int cleanup(long now) throws SQLException {
        try (var connection = database.getConnection(); var delete = connection.prepareStatement("""
                DELETE FROM file_shard_imports WHERE reservation_id IN (
                    SELECT reservation_id FROM file_shard_imports WHERE retain_until<=?
                    ORDER BY retain_until,reservation_id LIMIT 256
                )
                """)) {
            delete.setLong(1, now);
            return delete.executeUpdate();
        }
    }
}
