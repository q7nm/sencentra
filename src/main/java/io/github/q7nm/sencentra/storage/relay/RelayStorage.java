package io.github.q7nm.sencentra.storage.relay;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

import io.github.q7nm.sencentra.security.offline.OfflineReceipt;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.offline.FileShardHeader;
import io.github.q7nm.sencentra.files.offline.FileShardReceipt;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

public final class RelayStorage {

    public static final long MIB = 1024L * 1024;
    public static final long DEFAULT_QUOTA = 256 * MIB;
    public static final long DEFAULT_FILE_QUOTA = 128 * MIB;
    public static final long MAX_QUOTA = 1024 * 1024 * MIB;
    public static final long DISK_RESERVE = 256 * MIB;
    public static final int MAX_RESERVATIONS = 1024;
    public static final int MAX_RECEIPTS = 8192;
    public static final int MAX_RECEIPTS_PER_OWNER = 256;
    public static final long RECEIPT_RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1000;
    public static final int MAX_PER_OWNER = 64;
    public static final int MAX_CHUNK_BYTES = 256 * 1024;
    public static final int MAX_CHUNKS = 65536;
    public static final long MAX_RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1000;
    public static final long UPLOAD_WINDOW_MILLIS = 5 * 60_000;

    public enum Kind {

        MESSAGE, FILE
    }

    public record Capacity(long quota, long fileQuota, long allocated, long fileAllocated,
            long diskAvailable, long available, long fileAvailable, int reservations,
            int availableSlots) {
    }

    public record Reservation(String id, String ownerId, String destinationId, Kind kind,
            long reservedBytes, long uploadDeadline, long expiresAt) {
    }

    public static final int DOWNLOAD_PAGE_SIZE = 32;

    public record StoredObject(String id, String ownerId, Kind kind, long bytes,
            int chunkCount, long expiresAt) {

        public StoredObject {
            validateReservationId(id);
            validateId(ownerId);
            Objects.requireNonNull(kind);
            if (bytes <= 0 || bytes > MAX_QUOTA || chunkCount <= 0
                    || chunkCount > MAX_CHUNKS || expiresAt <= 0) {
                throw new IllegalArgumentException("Invalid stored object metadata");
            }
        }
    }

    private final DatabaseManager database;
    private final SettingsStorage settings;
    private volatile Predicate<String> messageAdmission = id -> true;

    public void setMessageAdmission(Predicate<String> policy) {
        messageAdmission = Objects.requireNonNull(policy);
    }

    public RelayStorage(DatabaseManager database, SettingsStorage settings) {
        this.database = Objects.requireNonNull(database);
        this.settings = Objects.requireNonNull(settings);
    }

    public synchronized void setLimits(long quota, long fileQuota) throws SQLException {
        if (quota < 0 || quota > MAX_QUOTA || fileQuota < 0 || fileQuota > quota) {
            throw new IllegalArgumentException("Invalid relay storage limits");
        }
        settings.saveSetting("relay_storage_limits", quota + ":" + fileQuota);
    }

    private long[] limits() throws SQLException {
        String[] parts = settings.findSetting("relay_storage_limits")
                .orElse(DEFAULT_QUOTA + ":" + DEFAULT_FILE_QUOTA).split(":", -1);
        return new long[] { Long.parseLong(parts[0]), Long.parseLong(parts[1]) };
    }

    public synchronized Capacity capacity() throws SQLException, IOException {
        long[] limits = limits();
        try (Connection connection = database.getConnection()) {
            cleanup(connection, System.currentTimeMillis());
            return capacity(connection, limits);
        }
    }

    public synchronized Capacity capacityFor(String ownerId) throws SQLException, IOException {
        validateId(ownerId);
        long[] limits = limits();
        try (Connection connection = database.getConnection()) {
            cleanup(connection, System.currentTimeMillis());
            Capacity capacity = capacity(connection, limits);
            try (var query = connection.prepareStatement("""
                    SELECT COUNT(*), COALESCE(SUM(reserved_bytes),0)
                    FROM relay_reservations WHERE owner_id=?
                    """)) {
                query.setString(1, ownerId);
                try (var result = query.executeQuery()) {
                    result.next();
                    int slots = Math.min(capacity.availableSlots(),
                            Math.max(0, MAX_PER_OWNER - result.getInt(1)));
                    slots = Math.min(slots, receiptSlots(connection, ownerId));
                    long available = slots == 0 ? 0
                            : Math.min(capacity.available(),
                                    Math.max(0, limits[0] / 4 - result.getLong(2)));
                    return new Capacity(capacity.quota(), capacity.fileQuota(),
                            capacity.allocated(), capacity.fileAllocated(), capacity.diskAvailable(),
                            available, Math.min(available, capacity.fileAvailable()),
                            capacity.reservations(), slots);
                }
            }
        }
    }

    private Capacity capacity(Connection connection, long[] limits) throws SQLException, IOException {
        try (var statement = connection.createStatement();
                var result = statement.executeQuery("""
                        SELECT COALESCE(SUM(reserved_bytes),0),
                            COALESCE(SUM(CASE WHEN kind='FILE' THEN reserved_bytes ELSE 0 END),0),
                            COALESCE(SUM(reserved_bytes-stored_bytes),0), COUNT(*)
                        FROM relay_reservations
                        """)) {
            result.next();
            long allocated = result.getLong(1);
            long fileAllocated = result.getLong(2);
            long outstanding = result.getLong(3);
            try (var local = connection.createStatement();
                    var rows = local.executeQuery(
                            "SELECT COALESCE(SUM(reserved_bytes-stored_bytes),0) FROM file_spools")) {
                rows.next();
                outstanding = Math.addExact(outstanding, rows.getLong(1));
            }
            int count = result.getInt(4);
            long disk = Math.max(0, Files.getFileStore(database.getDatabasePath())
                    .getUsableSpace() - DISK_RESERVE);
            long available = Math.max(0, Math.min(limits[0] - allocated, disk - outstanding));
            int slots = Math.min(Math.max(0, MAX_RESERVATIONS - count),
                    receiptSlots(connection, null));
            if (slots == 0)
                available = 0;
            return new Capacity(limits[0], limits[1], allocated, fileAllocated, disk,
                    available, Math.max(0, Math.min(available, limits[1] - fileAllocated)),
                    count, slots);
        }
    }

    public synchronized Optional<Reservation> reserve(String ownerId, String destinationId,
            Kind kind, long bytes, long retentionMillis) throws SQLException, IOException {
        return reserve(ownerId, destinationId, kind, bytes, retentionMillis, UUID.randomUUID().toString());
    }

    public synchronized Optional<Reservation> reserve(String ownerId, String destinationId,
            Kind kind, long bytes, long retentionMillis, String reservationId) throws SQLException, IOException {
        if (!CanonicalUuid.matchesParsed(reservationId)) {
            throw new IllegalArgumentException("Invalid reservation ID");
        }
        validateId(ownerId);
        validateId(destinationId);
        Objects.requireNonNull(kind);
        if (ownerId.equals(destinationId) || bytes <= 0 || bytes > MAX_QUOTA
                || retentionMillis <= 0 || retentionMillis > MAX_RETENTION_MILLIS) {
            throw new IllegalArgumentException("Invalid relay reservation");
        }
        if (kind == Kind.MESSAGE && !messageAdmission.test(ownerId))
            return Optional.empty();
        long[] limits = limits();
        long now = System.currentTimeMillis();
        try (Connection connection = database.getConnection();
                var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                cleanup(connection, now);
                try (var existing = connection.prepareStatement("""
                        SELECT 1 FROM relay_reservations WHERE reservation_id=?
                        UNION ALL SELECT 1 FROM relay_receipts WHERE reservation_id=?
                        UNION ALL SELECT 1 FROM relay_file_receipts WHERE reservation_id=?
                        """)) {
                    existing.setString(1, reservationId);
                    existing.setString(2, reservationId);
                    existing.setString(3, reservationId);
                    try (var result = existing.executeQuery()) {
                        if (result.next()) {
                            transaction.execute("COMMIT");
                            return Optional.empty();
                        }
                    }
                }
                Capacity capacity = capacity(connection, limits);
                long available = kind == Kind.FILE ? capacity.fileAvailable() : capacity.available();
                long ownerBytes;
                int ownerCount;
                try (var query = connection.prepareStatement("""
                        SELECT COUNT(*), COALESCE(SUM(reserved_bytes),0)
                        FROM relay_reservations WHERE owner_id=?
                        """)) {
                    query.setString(1, ownerId);
                    try (var result = query.executeQuery()) {
                        result.next();
                        ownerCount = result.getInt(1);
                        ownerBytes = result.getLong(2);
                    }
                }
                if (bytes > available || ownerCount >= MAX_PER_OWNER
                        || receiptSlots(connection, ownerId) == 0
                        || bytes > Math.max(0, limits[0] / 4 - ownerBytes)) {
                    transaction.execute("COMMIT");
                    return Optional.empty();
                }
                var reservation = new Reservation(reservationId, ownerId,
                        destinationId, kind, bytes, now + Math.min(retentionMillis, UPLOAD_WINDOW_MILLIS),
                        now + retentionMillis);
                try (var insert = connection.prepareStatement("""
                        INSERT INTO relay_reservations(reservation_id,owner_id,destination_id,kind,
                            reserved_bytes,upload_deadline,expires_at) VALUES(?,?,?,?,?,?,?)
                        """)) {
                    insert.setString(1, reservation.id());
                    insert.setString(2, ownerId);
                    insert.setString(3, destinationId);
                    insert.setString(4, kind.name());
                    insert.setLong(5, bytes);
                    insert.setLong(6, reservation.uploadDeadline());
                    insert.setLong(7, reservation.expiresAt());
                    insert.executeUpdate();
                }
                transaction.execute("COMMIT");
                return Optional.<Reservation>of(reservation);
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

    public synchronized boolean append(String ownerId, String id, int index, byte[] ciphertext)
            throws SQLException {
        validateId(ownerId);
        if (index < 0 || index >= MAX_CHUNKS || ciphertext == null
                || ciphertext.length == 0 || ciphertext.length > MAX_CHUNK_BYTES) {
            throw new IllegalArgumentException("Invalid relay chunk");
        }
        long now = System.currentTimeMillis();
        try (Connection connection = database.getConnection()) {
            connection.setAutoCommit(false);
            try {
                int updated;
                try (var update = connection.prepareStatement("""
                        UPDATE relay_reservations SET stored_bytes=stored_bytes+?
                        WHERE reservation_id=? AND owner_id=? AND committed=0
                            AND upload_deadline>? AND expires_at>?
                            AND stored_bytes<=reserved_bytes-?
                            AND NOT EXISTS(SELECT 1 FROM relay_chunks
                                WHERE reservation_id=? AND chunk_index=?)
                        """)) {
                    update.setInt(1, ciphertext.length);
                    update.setString(2, id);
                    update.setString(3, ownerId);
                    update.setLong(4, now);
                    update.setLong(5, now);
                    update.setInt(6, ciphertext.length);
                    update.setString(7, id);
                    update.setInt(8, index);
                    updated = update.executeUpdate();
                }
                if (updated != 1) {
                    connection.rollback();
                    return false;
                }
                try (var insert = connection.prepareStatement("""
                        INSERT INTO relay_chunks(reservation_id,chunk_index,ciphertext) VALUES(?,?,?)
                        """)) {
                    insert.setString(1, id);
                    insert.setInt(2, index);
                    insert.setBytes(3, ciphertext);
                    insert.executeUpdate();
                }
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        }
    }

    public synchronized boolean commit(String ownerId, String id) throws SQLException {
        return commit(ownerId, id, null);
    }

    public synchronized boolean commit(String ownerId, String id, String relayId) throws SQLException {
        try (Connection connection = database.getConnection();
                var update = connection.prepareStatement("""
                        UPDATE relay_reservations SET committed=1
                        WHERE reservation_id=? AND owner_id=? AND committed=0
                            AND upload_deadline>? AND expires_at>? AND stored_bytes=reserved_bytes
                            AND (SELECT COUNT(*) FROM relay_chunks WHERE reservation_id=?)
                                = (SELECT COALESCE(MAX(chunk_index),-1)+1 FROM relay_chunks
                                    WHERE reservation_id=?)
                        """)) {
            long now = System.currentTimeMillis();
            if (!validForCommit(connection, ownerId, id, relayId, now))
                return false;
            update.setString(1, id);
            update.setString(2, ownerId);
            update.setLong(3, now);
            update.setLong(4, now);
            update.setString(5, id);
            update.setString(6, id);
            return update.executeUpdate() == 1;
        }
    }

    private boolean validForCommit(Connection connection, String ownerId, String id, String relayId, long now)
            throws SQLException {
        String destination;
        long bytes, expiresAt;
        try (var query = connection.prepareStatement("""
                SELECT kind,destination_id,reserved_bytes,expires_at FROM relay_reservations
                WHERE reservation_id=? AND owner_id=? AND committed=0 AND upload_deadline>? AND expires_at>?
                    AND stored_bytes=reserved_bytes
                """)) {
            query.setString(1, id);
            query.setString(2, ownerId);
            query.setLong(3, now);
            query.setLong(4, now);
            try (var row = query.executeQuery()) {
                if (!row.next())
                    return false;
                if ("MESSAGE".equals(row.getString(1)))
                    return true;
                destination = row.getString(2);
                bytes = row.getLong(3);
                expiresAt = row.getLong(4);
            }
        }
        if (relayId == null || bytes > FileShardHeader.ENCODED_BYTES
                + (long) FileShardHeader.MAX_CHUNKS * (FileManifest.CHUNK_BYTES
                        + FileManifest.CHUNK_OVERHEAD))
            return false;
        try (var query = connection.prepareStatement("""
                SELECT chunk_index,ciphertext FROM relay_chunks WHERE reservation_id=? ORDER BY chunk_index
                """)) {
            query.setString(1, id);
            try (var rows = query.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != 0)
                    return false;
                var header = FileShardHeader.decode(rows.getBytes(2));
                header.verify();
                if (!header.sourceId().equals(ownerId) || !header.destinationId().equals(destination)
                        || !header.relayId().equals(relayId) || !header.reservationId().equals(id)
                        || header.range().objectBytes() != bytes || header.expiresAt() <= now
                        || header.expiresAt() > expiresAt || header.createdAt() > now + 300_000
                        || expiresAt - header.expiresAt() > 45_000)
                    return false;
                var digest = new FileShardHeader.Digest(header.range());
                for (int index = 1; index < header.range().objectChunks(); index++) {
                    if (!rows.next() || rows.getInt(1) != index)
                        return false;
                    digest.add(header.range().firstChunk() + index - 1, rows.getBytes(2));
                }
                return !rows.next() && digest.verifies(header);
            }
        } catch (IOException | GeneralSecurityException | IllegalArgumentException exception) {
            return false;
        }
    }

    public synchronized boolean cancelUpload(String ownerId, String id) throws SQLException {
        try (Connection connection = database.getConnection();
                var delete = connection.prepareStatement("""
                        DELETE FROM relay_reservations
                        WHERE reservation_id=? AND owner_id=? AND committed=0
                        """)) {
            delete.setString(1, id);
            delete.setString(2, ownerId);
            return delete.executeUpdate() == 1;
        }
    }

    public List<StoredObject> listForRecipient(String recipientId, String afterId)
            throws SQLException {
        validateId(recipientId);
        if (afterId != null)
            validateReservationId(afterId);
        try (Connection connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT r.reservation_id, r.owner_id, r.kind, r.reserved_bytes,
                            r.expires_at, (SELECT COUNT(*) FROM relay_chunks c
                                WHERE c.reservation_id=r.reservation_id) AS chunk_count
                        FROM relay_reservations r
                        WHERE r.destination_id=? AND r.committed=1 AND r.expires_at>?
                            AND r.reservation_id>?
                        ORDER BY r.reservation_id LIMIT ?
                        """)) {
            query.setString(1, recipientId);
            query.setLong(2, System.currentTimeMillis());
            query.setString(3, afterId == null ? "" : afterId);
            query.setInt(4, DOWNLOAD_PAGE_SIZE);
            var objects = new ArrayList<StoredObject>();
            try (var result = query.executeQuery()) {
                while (result.next()) {
                    objects.add(new StoredObject(result.getString("reservation_id"),
                            result.getString("owner_id"), Kind.valueOf(result.getString("kind")),
                            result.getLong("reserved_bytes"), result.getInt("chunk_count"),
                            result.getLong("expires_at")));
                }
            }
            return List.copyOf(objects);
        }
    }

    public Optional<byte[]> readChunk(String recipientId, String reservationId, int index)
            throws SQLException {
        validateId(recipientId);
        validateReservationId(reservationId);
        if (index < 0 || index >= MAX_CHUNKS) {
            throw new IllegalArgumentException("Invalid chunk index");
        }
        try (Connection connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT c.ciphertext FROM relay_chunks c
                        JOIN relay_reservations r ON r.reservation_id=c.reservation_id
                        WHERE r.destination_id=? AND r.reservation_id=? AND c.chunk_index=?
                            AND r.committed=1 AND r.expires_at>?
                        """)) {
            query.setString(1, recipientId);
            query.setString(2, reservationId);
            query.setInt(3, index);
            query.setLong(4, System.currentTimeMillis());
            try (var result = query.executeQuery()) {
                return result.next() ? Optional.of(result.getBytes(1)) : Optional.empty();
            }
        }
    }

    private static void validateReservationId(String id) {
        if (id == null || !CanonicalUuid.matchesParsed(id)) {
            throw new IllegalArgumentException("Invalid reservation ID");
        }
    }

    private int receiptSlots(Connection connection, String ownerId) throws SQLException {
        String sql = ownerId == null
                ? "SELECT (SELECT COUNT(*) FROM relay_receipts)+(SELECT COUNT(*) FROM relay_file_receipts)"
                        + "+(SELECT COUNT(*) FROM relay_reservations)"
                : "SELECT (SELECT COUNT(*) FROM relay_receipts WHERE sender_id=?)+"
                        + "(SELECT COUNT(*) FROM relay_file_receipts WHERE sender_id=?)+"
                        + "(SELECT COUNT(*) FROM relay_reservations WHERE owner_id=?)";
        try (var query = connection.prepareStatement(sql)) {
            if (ownerId != null) {
                query.setString(1, ownerId);
                query.setString(2, ownerId);
                query.setString(3, ownerId);
            }
            try (var result = query.executeQuery()) {
                result.next();
                int limit = ownerId == null ? MAX_RECEIPTS : MAX_RECEIPTS_PER_OWNER;
                return Math.max(0, limit - result.getInt(1));
            }
        }
    }

    public synchronized boolean acceptReceipt(String localRelayId, String authenticatedRecipient,
            OfflineReceipt receipt) throws SQLException, GeneralSecurityException, IOException {
        if (!localRelayId.equals(receipt.relayId())
                || !authenticatedRecipient.equals(receipt.recipientId())) {
            throw new GeneralSecurityException("Receipt identity mismatch");
        }
        receipt.verify();
        long now = System.currentTimeMillis();
        try (var connection = database.getConnection(); var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                cleanup(connection, now);
                try (var query = connection.prepareStatement("""
                        SELECT message_id, sender_id, recipient_id, signature, relay_id
                        FROM relay_receipts WHERE reservation_id=?
                        """)) {
                    query.setString(1, receipt.reservationId());
                    try (var result = query.executeQuery()) {
                        if (result.next()) {
                            boolean same = receipt.messageId().equals(result.getString(1))
                                    && receipt.senderId().equals(result.getString(2))
                                    && receipt.recipientId().equals(result.getString(3))
                                    && MessageDigest.isEqual(receipt.signature(), result.getBytes(4))
                                    && receipt.relayId().equals(result.getString(5));
                            transaction.execute("COMMIT");
                            return same;
                        }
                    }
                }
                try (var insert = connection.prepareStatement("""
                        INSERT INTO relay_receipts(reservation_id, relay_id, message_id, sender_id,
                            recipient_id, recipient_key, signature, expires_at)
                        SELECT reservation_id, ?, ?, owner_id, destination_id, ?, ?, ?
                        FROM relay_reservations WHERE reservation_id=? AND owner_id=?
                            AND destination_id=? AND kind='MESSAGE' AND committed=1 AND expires_at>?
                            AND ((SELECT COUNT(*) FROM relay_receipts)+(SELECT COUNT(*) FROM relay_file_receipts))<?
                            AND ((SELECT COUNT(*) FROM relay_receipts WHERE sender_id=?)
                                +(SELECT COUNT(*) FROM relay_file_receipts WHERE sender_id=?))<?
                        """)) {
                    insert.setString(1, receipt.relayId());
                    insert.setString(2, receipt.messageId());
                    insert.setBytes(3, receipt.recipientKey());
                    insert.setBytes(4, receipt.signature());
                    insert.setLong(5, now + RECEIPT_RETENTION_MILLIS);
                    insert.setString(6, receipt.reservationId());
                    insert.setString(7, receipt.senderId());
                    insert.setString(8, receipt.recipientId());
                    insert.setLong(9, now);
                    insert.setInt(10, MAX_RECEIPTS);
                    insert.setString(11, receipt.senderId());
                    insert.setString(12, receipt.senderId());
                    insert.setInt(13, MAX_RECEIPTS_PER_OWNER);
                    if (insert.executeUpdate() != 1) {
                        transaction.execute("COMMIT");
                        return false;
                    }
                }
                try (var delete = connection.prepareStatement("""
                        DELETE FROM relay_reservations WHERE reservation_id=? AND owner_id=?
                            AND destination_id=? AND kind='MESSAGE' AND committed=1
                        """)) {
                    delete.setString(1, receipt.reservationId());
                    delete.setString(2, receipt.senderId());
                    delete.setString(3, receipt.recipientId());
                    if (delete.executeUpdate() != 1)
                        throw new SQLException("Receipt object disappeared");
                }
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
    }

    public synchronized boolean acceptFileReceipt(String localRelayId, String authenticatedRecipient,
            FileShardReceipt receipt) throws SQLException, GeneralSecurityException, IOException {
        var header = receipt.header();
        if (!localRelayId.equals(header.relayId()) || !authenticatedRecipient.equals(header.destinationId()))
            throw new GeneralSecurityException("File receipt identity mismatch");
        receipt.verify();
        long now = System.currentTimeMillis();
        byte[] encoded = receipt.encode();
        try (var connection = database.getConnection(); var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                cleanup(connection, now);
                try (var query = connection.prepareStatement("""
                        SELECT receipt FROM relay_file_receipts WHERE reservation_id=?
                        """)) {
                    query.setString(1, header.reservationId());
                    try (var result = query.executeQuery()) {
                        if (result.next()) {
                            boolean same = MessageDigest.isEqual(encoded, result.getBytes(1));
                            transaction.execute("COMMIT");
                            return same;
                        }
                    }
                }
                try (var insert = connection.prepareStatement("""
                        INSERT INTO relay_file_receipts(reservation_id,sender_id,recipient_id,receipt,expires_at)
                        SELECT r.reservation_id,r.owner_id,r.destination_id,?,?
                        FROM relay_reservations r JOIN relay_chunks c ON c.reservation_id=r.reservation_id
                        WHERE r.reservation_id=? AND r.owner_id=? AND r.destination_id=?
                            AND r.kind='FILE' AND r.committed=1 AND r.expires_at>?
                            AND c.chunk_index=0 AND c.ciphertext=?
                            AND ((SELECT COUNT(*) FROM relay_receipts)+(SELECT COUNT(*) FROM relay_file_receipts))<?
                            AND ((SELECT COUNT(*) FROM relay_receipts WHERE sender_id=?)
                                +(SELECT COUNT(*) FROM relay_file_receipts WHERE sender_id=?))<?
                        """)) {
                    insert.setBytes(1, encoded);
                    insert.setLong(2, now + RECEIPT_RETENTION_MILLIS);
                    insert.setString(3, header.reservationId());
                    insert.setString(4, header.sourceId());
                    insert.setString(5, header.destinationId());
                    insert.setLong(6, now);
                    insert.setBytes(7, header.encode());
                    insert.setInt(8, MAX_RECEIPTS);
                    insert.setString(9, header.sourceId());
                    insert.setString(10, header.sourceId());
                    insert.setInt(11, MAX_RECEIPTS_PER_OWNER);
                    if (insert.executeUpdate() != 1) {
                        transaction.execute("COMMIT");
                        return false;
                    }
                }
                try (var delete = connection.prepareStatement("""
                        DELETE FROM relay_reservations WHERE reservation_id=? AND owner_id=?
                            AND destination_id=? AND kind='FILE' AND committed=1
                        """)) {
                    delete.setString(1, header.reservationId());
                    delete.setString(2, header.sourceId());
                    delete.setString(3, header.destinationId());
                    if (delete.executeUpdate() != 1)
                        throw new SQLException("File receipt object disappeared");
                }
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
    }

    public List<FileShardReceipt> listFileReceipts(String senderId, String afterId)
            throws SQLException, IOException {
        validateId(senderId);
        if (afterId != null)
            validateReservationId(afterId);
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT receipt FROM relay_file_receipts WHERE sender_id=? AND reservation_id>?
                            AND expires_at>? ORDER BY reservation_id LIMIT ?
                        """)) {
            query.setString(1, senderId);
            query.setString(2, afterId == null ? "" : afterId);
            query.setLong(3, System.currentTimeMillis());
            query.setInt(4, DOWNLOAD_PAGE_SIZE);
            var receipts = new ArrayList<FileShardReceipt>();
            try (var rows = query.executeQuery()) {
                while (rows.next())
                    receipts.add(FileShardReceipt.decode(rows.getBytes(1)));
            }
            return List.copyOf(receipts);
        }
    }

    public List<OfflineReceipt> listReceipts(String senderId, String afterId) throws SQLException {
        validateId(senderId);
        if (afterId != null)
            validateReservationId(afterId);
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT relay_id, reservation_id, message_id, sender_id, recipient_id,
                            recipient_key, signature FROM relay_receipts
                        WHERE sender_id=? AND reservation_id>? AND expires_at>?
                        ORDER BY reservation_id LIMIT ?
                        """)) {
            query.setString(1, senderId);
            query.setString(2, afterId == null ? "" : afterId);
            query.setLong(3, System.currentTimeMillis());
            query.setInt(4, DOWNLOAD_PAGE_SIZE);
            var receipts = new ArrayList<OfflineReceipt>();
            try (var result = query.executeQuery()) {
                while (result.next())
                    receipts.add(new OfflineReceipt(result.getString(1),
                            result.getString(2), result.getString(3), result.getString(4),
                            result.getString(5), result.getBytes(6), result.getBytes(7)));
            }
            return List.copyOf(receipts);
        }
    }

    public synchronized void cleanupExpired() throws SQLException {
        try (Connection connection = database.getConnection()) {
            cleanup(connection, System.currentTimeMillis());
        }
    }

    private void cleanup(Connection connection, long now) throws SQLException {
        try (var delete = connection.prepareStatement("DELETE FROM relay_file_receipts WHERE expires_at<=?")) {
            delete.setLong(1, now);
            delete.executeUpdate();
        }
        try (var delete = connection.prepareStatement("DELETE FROM relay_receipts WHERE expires_at<=?")) {
            delete.setLong(1, now);
            delete.executeUpdate();
        }
        try (var delete = connection.prepareStatement("""
                DELETE FROM relay_reservations WHERE expires_at<=?
                    OR (committed=0 AND upload_deadline<=?)
                """)) {
            delete.setLong(1, now);
            delete.setLong(2, now);
            delete.executeUpdate();
        }
    }

    private static void validateId(String id) {
        if (id == null || !NodeIdentity.isCanonicalId(id)) {
            throw new IllegalArgumentException("Invalid node ID");
        }
    }
}
