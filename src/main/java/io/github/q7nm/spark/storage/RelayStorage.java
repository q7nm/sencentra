package io.github.q7nm.spark.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

public final class RelayStorage {

    public static final long MIB = 1024L * 1024;
    public static final long DEFAULT_QUOTA = 256 * MIB;
    public static final long DEFAULT_FILE_QUOTA = 128 * MIB;
    public static final long MAX_QUOTA = 1024 * 1024 * MIB;
    public static final long DISK_RESERVE = 256 * MIB;
    public static final int MAX_RESERVATIONS = 1024;
    public static final int MAX_PER_OWNER = 64;
    public static final int MAX_CHUNK_BYTES = 256 * 1024;
    public static final int MAX_CHUNKS = 65536;
    public static final long MAX_RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1000;
    public static final long UPLOAD_WINDOW_MILLIS = 5 * 60_000;

    public enum Kind { MESSAGE, FILE }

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
        return new long[]{Long.parseLong(parts[0]), Long.parseLong(parts[1])};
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
                    long available = slots == 0 ? 0 : Math.min(capacity.available(),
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
            int count = result.getInt(4);
            long disk = Math.max(0, Files.getFileStore(database.getDatabasePath())
                    .getUsableSpace() - DISK_RESERVE);
            long available = Math.max(0, Math.min(limits[0] - allocated, disk - outstanding));
            if (count >= MAX_RESERVATIONS) available = 0;
            return new Capacity(limits[0], limits[1], allocated, fileAllocated, disk,
                    available, Math.max(0, Math.min(available, limits[1] - fileAllocated)),
                    count, Math.max(0, MAX_RESERVATIONS - count));
        }
    }

    public synchronized Optional<Reservation> reserve(String ownerId, String destinationId,
            Kind kind, long bytes, long retentionMillis) throws SQLException, IOException {
        return reserve(ownerId, destinationId, kind, bytes, retentionMillis, UUID.randomUUID().toString());
    }

    public synchronized Optional<Reservation> reserve(String ownerId, String destinationId,
            Kind kind, long bytes, long retentionMillis, String reservationId) throws SQLException, IOException {
        if (!UUID.fromString(reservationId).toString().equals(reservationId)) {
            throw new IllegalArgumentException("Invalid reservation ID");
        }
        validateId(ownerId);
        validateId(destinationId);
        Objects.requireNonNull(kind);
        if (ownerId.equals(destinationId) || bytes <= 0 || bytes > MAX_QUOTA
                || retentionMillis <= 0 || retentionMillis > MAX_RETENTION_MILLIS) {
            throw new IllegalArgumentException("Invalid relay reservation");
        }
        long[] limits = limits();
        long now = System.currentTimeMillis();
        try (Connection connection = database.getConnection();
                var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                cleanup(connection, now);
                try (var existing = connection.prepareStatement("""
                        SELECT 1 FROM relay_reservations WHERE reservation_id=?
                        """)) {
                    existing.setString(1, reservationId);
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
                return Optional.of(reservation);
            } catch (SQLException | IOException | RuntimeException exception) {
                try { transaction.execute("ROLLBACK"); }
                catch (SQLException rollback) { exception.addSuppressed(rollback); }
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
            update.setString(1, id);
            update.setString(2, ownerId);
            update.setLong(3, now);
            update.setLong(4, now);
            update.setString(5, id);
            update.setString(6, id);
            return update.executeUpdate() == 1;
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
        if (afterId != null) validateReservationId(afterId);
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
        if (id == null || !UUID.fromString(id).toString().equals(id)) {
            throw new IllegalArgumentException("Invalid reservation ID");
        }
    }

    public synchronized void cleanupExpired() throws SQLException {
        try (Connection connection = database.getConnection()) {
            cleanup(connection, System.currentTimeMillis());
        }
    }

    private void cleanup(Connection connection, long now) throws SQLException {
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
        if (id == null || !id.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid node ID");
        }
    }
}
