package io.github.q7nm.sencentra.files.storage;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.crypto.FileProof;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.model.FileWorkProgress.Phase;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SQLiteOperationEvent;
import io.github.q7nm.sencentra.storage.SettingsStorage;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * File operations on independent transfers may overlap. Progress callbacks must
 * not
 * call back into this spool or wait for another operation on it.
 */
public final class FileSpool implements AutoCloseable {

    private static final int KEY_BYTES = 32;
    private static final int MAX_TRANSFERS = 1024;
    private static final int PREPARATION_BATCH = 16;
    private static final int VERIFICATION_BATCH = 16;
    private final DatabaseManager database;
    private final SettingsStorage settings;
    private final String localId;
    private final HistoryEncryptionService metadataEncryption;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock(true);
    private final Map<String, TransferLock> transferLocks = new HashMap<>();
    private boolean closed;

    private static final class TransferLock {
        final ReentrantLock lock = new ReentrantLock();
        int users;
    }

    private record HeldTransfer(String id, TransferLock entry) {
    }

    // Lifecycle is always acquired before transfer locks. Keep entries only while
    // held or awaited.
    private void requireExternalOperation() {
        if (lifecycle.getReadHoldCount() != 0 || lifecycle.isWriteLockedByCurrentThread())
            throw new IllegalStateException("Reentrant file spool operation");
    }

    private HeldTransfer acquireTransfer(String id) {
        TransferLock entry;
        synchronized (transferLocks) {
            entry = transferLocks.computeIfAbsent(id, ignored -> new TransferLock());
            entry.users++;
        }
        entry.lock.lock();
        return new HeldTransfer(id, entry);
    }

    private void releaseTransfer(HeldTransfer held) {
        var entry = held.entry();
        entry.lock.unlock();
        synchronized (transferLocks) {
            if (--entry.users == 0)
                transferLocks.remove(held.id());
        }
    }

    private final class Operation {
        private final List<HeldTransfer> held = new ArrayList<>(2);

        void release() {
            try {
                for (int i = held.size() - 1; i >= 0; i--)
                    releaseTransfer(held.get(i));
            } finally {
                lifecycle.readLock().unlock();
            }
        }
    }

    private Operation beginOperation(String... ids) {
        requireExternalOperation();
        for (String id : ids) {
            if (id == null || !CanonicalUuid.matchesParsed(id))
                throw new IllegalArgumentException("Invalid transfer ID");
        }
        var operation = new Operation();
        lifecycle.readLock().lock();
        boolean acquired = false;
        try {
            ensureOpen();
            if (ids.length == 1) {
                operation.held.add(acquireTransfer(ids[0]));
            } else if (ids.length > 1) {
                for (String id : Arrays.stream(ids).distinct().sorted().toList())
                    operation.held.add(acquireTransfer(id));
            }
            acquired = true;
            return operation;
        } finally {
            if (!acquired)
                operation.release();
        }
    }

    public enum Direction {
        IN, OUT
    }

    public enum State {
        PREPARING, RECEIVING, COMPLETE
    }

    public record Snapshot(FileManifest manifest, Direction direction, State state,
            long reservedBytes, long storedBytes, int receivedChunks, long confirmedPlaintextBytes, long completedAt,
            long exportedAt) {
    }

    public record Usage(long quotaBytes, long reservedBytes, long storedBytes, int transfers) {
    }

    private record Row(String sourceId, String destinationId, Direction direction, State state,
            byte[] metadata, long reserved, long stored, long completedAt, long exportedAt) {
    }

    private record Secret(FileManifest manifest, byte[] key) implements AutoCloseable {
        @Override
        public void close() {
            Arrays.fill(key, (byte) 0);
        }
    }

    public FileSpool(DatabaseManager database, String localId, byte[] metadataKey) {
        this.database = Objects.requireNonNull(database);
        if (localId == null || !NodeIdentity.isCanonicalId(localId)) {
            throw new IllegalArgumentException("Invalid local node ID");
        }
        this.localId = localId;
        this.settings = new SettingsStorage(database);
        this.metadataEncryption = new HistoryEncryptionService(metadataKey);
    }

    public static FileSpool open(DatabaseManager database, String localId, VaultManager vault)
            throws GeneralSecurityException {
        byte[] key = vault.deriveKey("file-spool-v1");
        try {
            return new FileSpool(database, localId, key);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    public FileStoragePolicy policy() throws SQLException {
        var operation = beginOperation();
        try {
            return FileStoragePolicy.load(settings);
        } finally {
            operation.release();
        }
    }

    public void setPolicy(FileStoragePolicy policy) throws SQLException {
        requireExternalOperation();
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            ensureOpen();
            Objects.requireNonNull(policy).save(settings);
        } finally {
            lock.unlock();
        }
    }

    public Usage usage() throws SQLException {
        var operation = beginOperation();
        try {
            long quota = FileStoragePolicy.load(settings).quotaBytes();
            try (var connection = database.getConnection()) {
                return usage(connection, quota);
            }
        } finally {
            operation.release();
        }
    }

    private Usage usage(Connection connection, long quota) throws SQLException {
        try (var query = connection.createStatement();
                var result = query.executeQuery("""
                        SELECT COALESCE(SUM(reserved_bytes),0),COALESCE(SUM(stored_bytes),0),COUNT(*)
                        FROM file_spools
                        """)) {
            result.next();
            return new Usage(quota, result.getLong(1), result.getLong(2), result.getInt(3));
        }
    }

    public FileManifest prepareOutgoing(Path source, String destinationId, String mediaType)
            throws IOException, GeneralSecurityException, SQLException {
        return prepareOutgoing(source, destinationId, mediaType, FileWorkProgress.NONE);
    }

    public FileManifest prepareOutgoing(Path source, String destinationId, String mediaType,
            FileWorkProgress progress)
            throws IOException, GeneralSecurityException, SQLException {
        String transferId = UUID.randomUUID().toString();
        var operation = beginOperation(transferId);
        try {
            Objects.requireNonNull(progress);
            if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Source must be a regular file");
            }
            return prepareOutgoing(transferId, source.getFileName().toString(), Files.size(source), destinationId,
                    mediaType, () -> Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS), progress);
        } finally {
            operation.release();
        }
    }

    public FileManifest prepareOutgoing(byte[] source, String fileName, String destinationId,
            String mediaType)
            throws IOException, GeneralSecurityException, SQLException {
        return prepareOutgoing(source, fileName, destinationId, mediaType, FileWorkProgress.NONE);
    }

    public FileManifest prepareOutgoing(byte[] source, String fileName, String destinationId,
            String mediaType,
            FileWorkProgress progress) throws IOException, GeneralSecurityException, SQLException {
        String transferId = UUID.randomUUID().toString();
        var operation = beginOperation(transferId);
        try {
            Objects.requireNonNull(source);
            Objects.requireNonNull(progress);
            return prepareOutgoing(transferId, fileName, source.length, destinationId, mediaType,
                    () -> new ByteArrayInputStream(source), progress);
        } finally {
            operation.release();
        }
    }

    @FunctionalInterface
    private interface SourceInput {
        InputStream open() throws IOException;
    }

    private FileManifest prepareOutgoing(String transferId, String fileName, long size, String destinationId,
            String mediaType, SourceInput source,
            FileWorkProgress progress)
            throws IOException, GeneralSecurityException, SQLException {
        if (size < 0 || size > FileManifest.MAX_FILE_BYTES)
            throw new IOException("File exceeds maximum size");
        FileWorkProgress.report(progress, Phase.HASHING, 0, size);
        var hash = MessageDigest.getInstance("SHA-256");
        try (InputStream input = source.open()) {
            byte[] buffer = new byte[FileManifest.CHUNK_BYTES];
            try {
                long count = 0;
                for (int n; (n = input.read(buffer)) != -1;) {
                    count += n;
                    if (count > size)
                        throw new IOException("Source changed during preparation");
                    hash.update(buffer, 0, n);
                    FileWorkProgress.report(progress, Phase.HASHING, count, size);
                }
                if (count != size)
                    throw new IOException("Source changed during preparation");
            } finally {
                Arrays.fill(buffer, (byte) 0);
            }
        }
        FileManifest manifest = new FileManifest(transferId, localId, destinationId,
                System.currentTimeMillis(), fileName, mediaType, size,
                HexFormat.of().formatHex(hash.digest()));
        byte[] key = FileChunkCipher.generateKey();
        boolean reserved = false;
        try {
            FileWorkProgress.report(progress, Phase.ENCRYPTING, 0, size);
            reserve(manifest, key, Direction.OUT);
            reserved = true;
            try (var cipher = new FileChunkCipher(manifest, key);
                    InputStream input = source.open()) {
                writePreparedChunks(manifest, cipher, index -> input.readNBytes(manifest.plaintextBytes(index)),
                        progress);
                if (input.read() != -1)
                    throw new IOException("Source grew during preparation");
            }
            complete(manifest.transferId(), progress);
            return manifest;
        } catch (IOException | GeneralSecurityException | SQLException | RuntimeException exception) {
            if (reserved) {
                try {
                    discardLocked(manifest.transferId());
                } catch (SQLException cleanup) {
                    exception.addSuppressed(cleanup);
                }
            }
            throw exception;
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    public FileManifest copyOutgoing(String originalId, String destinationId, FileWorkProgress progress)
            throws SQLException, IOException, GeneralSecurityException {
        String transferId = UUID.randomUUID().toString();
        var operation = beginOperation(originalId, transferId);
        try {
            Objects.requireNonNull(progress);
            var row = requireRow(originalId);
            if (row.state() != State.COMPLETE)
                throw new IOException("Original file is incomplete");
            try (var original = openSecret(originalId, row)) {
                var source = original.manifest();
                var manifest = new FileManifest(transferId, localId, destinationId,
                        System.currentTimeMillis(),
                        source.fileName(), source.mediaType(), source.size(), source.sha256());
                byte[] key = FileChunkCipher.generateKey();
                boolean reserved = false;
                try {
                    FileWorkProgress.report(progress, Phase.ENCRYPTING, 0, source.size());
                    reserve(manifest, key, Direction.OUT);
                    reserved = true;
                    try (var connection = database.getConnection();
                            var oldCipher = new FileChunkCipher(source, original.key());
                            var newCipher = new FileChunkCipher(manifest, key)) {
                        writePreparedChunks(manifest, newCipher, index -> {
                            byte[] ciphertext = readChunk(connection, originalId, index);
                            if (ciphertext == null)
                                throw new EOFException("Original file chunk missing");
                            return oldCipher.decrypt(index, ciphertext);
                        }, progress);
                    }
                    complete(manifest.transferId(), progress);
                    return manifest;
                } catch (SQLException | IOException | GeneralSecurityException | RuntimeException e) {
                    if (reserved)
                        try {
                            discardLocked(manifest.transferId());
                        } catch (SQLException cleanup) {
                            e.addSuppressed(cleanup);
                        }
                    throw e;
                } finally {
                    Arrays.fill(key, (byte) 0);
                }
            }
        } finally {
            operation.release();
        }
    }

    @FunctionalInterface
    private interface PlainChunk {
        byte[] read(int index) throws SQLException, IOException, GeneralSecurityException;
    }

    private void writePreparedChunks(FileManifest manifest, FileChunkCipher cipher, PlainChunk source,
            FileWorkProgress progress) throws SQLException, IOException, GeneralSecurityException {
        try (var connection = database.getConnection();
                var transaction = connection.createStatement();
                var insert = connection.prepareStatement("""
                        INSERT INTO file_spool_chunks(transfer_id,chunk_index,ciphertext) VALUES(?,?,?)
                        """);
                var update = connection.prepareStatement("""
                        UPDATE file_spools SET stored_bytes=stored_bytes+?
                        WHERE transfer_id=? AND direction='OUT' AND state='PREPARING'
                            AND source_id=? AND destination_id=? AND stored_bytes+?<=reserved_bytes
                        """)) {
            for (int first = 0; first < manifest.chunkCount(); first += PREPARATION_BATCH) {
                int end = Math.min(first + PREPARATION_BATCH, manifest.chunkCount());
                byte[][] batch = new byte[end - first][];
                long stored = 0;
                try {
                    for (int index = first; index < end; index++) {
                        FileWorkProgress.report(progress, Phase.ENCRYPTING,
                                Math.min(manifest.size(), (long) index * FileManifest.CHUNK_BYTES), manifest.size());
                        byte[] plain = source.read(index);
                        try {
                            if (plain.length != manifest.plaintextBytes(index))
                                throw new EOFException("Source truncated");
                            byte[] encrypted = cipher.encrypt(index, plain);
                            batch[index - first] = encrypted;
                            stored += encrypted.length;
                        } finally {
                            Arrays.fill(plain, (byte) 0);
                        }
                    }
                    transaction.execute("BEGIN IMMEDIATE");
                    try {
                        if (!hasDiskSpace(stored))
                            throw new IOException("Insufficient free disk space");
                        update.setLong(1, stored);
                        update.setString(2, manifest.transferId());
                        update.setString(3, manifest.sourceId());
                        update.setString(4, manifest.destinationId());
                        update.setLong(5, stored);
                        if (update.executeUpdate() != 1)
                            throw new SQLException("File reservation unavailable");
                        for (int index = first; index < end; index++) {
                            insert.setString(1, manifest.transferId());
                            insert.setInt(2, index);
                            insert.setBytes(3, batch[index - first]);
                            if (insert.executeUpdate() != 1)
                                throw new SQLException("File chunk not stored");
                        }
                        transaction.execute("COMMIT");
                    } catch (IOException | SQLException | RuntimeException exception) {
                        try {
                            transaction.execute("ROLLBACK");
                        } catch (SQLException rollback) {
                            exception.addSuppressed(rollback);
                        }
                        throw exception;
                    }
                    FileWorkProgress.report(progress, Phase.ENCRYPTING,
                            Math.min(manifest.size(), (long) end * FileManifest.CHUNK_BYTES), manifest.size());
                } finally {
                    for (byte[] chunk : batch)
                        if (chunk != null)
                            Arrays.fill(chunk, (byte) 0);
                }
            }
        }
    }

    public Optional<FileManifest> outgoingManifest(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        var operation = beginOperation(transferId);
        try {
            return liveManifest(transferId, Direction.OUT);
        } finally {
            operation.release();
        }
    }

    public Optional<FileManifest> incomingManifest(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        var operation = beginOperation(transferId);
        try {
            return liveManifest(transferId, Direction.IN);
        } finally {
            operation.release();
        }
    }

    private Optional<FileManifest> liveManifest(String transferId, Direction direction)
            throws SQLException, IOException, GeneralSecurityException {
        ensureOpen();
        Row row = findRow(transferId);
        if (row == null || row.direction() != direction
                || (direction == Direction.OUT && row.state() != State.COMPLETE)
                || (direction == Direction.IN && row.state() == State.PREPARING))
            return Optional.empty();
        try (var secret = openSecret(transferId, row)) {
            return Optional.of(secret.manifest());
        }
    }

    public void acceptIncoming(FileManifest manifest, byte[] key)
            throws IOException, GeneralSecurityException, SQLException {
        var operation = beginOperation(Objects.requireNonNull(manifest).transferId());
        try {
            if (!localId.equals(manifest.destinationId()))
                throw new SecurityException("Wrong file recipient");
            if (key == null || key.length != KEY_BYTES)
                throw new IllegalArgumentException("Invalid file key");
            Row existing = findRow(manifest.transferId());
            if (existing != null) {
                try (var secret = openSecret(manifest.transferId(), existing)) {
                    if (existing.direction() != Direction.IN || !manifest.equals(secret.manifest())
                            || !MessageDigest.isEqual(key, secret.key())) {
                        throw new GeneralSecurityException("Conflicting file offer");
                    }
                }
                return;
            }
            reserve(manifest, key, Direction.IN);
        } finally {
            operation.release();
        }
    }

    private void reserve(FileManifest manifest, byte[] key, Direction direction)
            throws IOException, GeneralSecurityException, SQLException {
        if (key == null || key.length != KEY_BYTES)
            throw new IllegalArgumentException("Invalid file key");
        if (!(direction == Direction.OUT ? manifest.sourceId() : manifest.destinationId()).equals(localId)) {
            throw new SecurityException("File does not belong to local node");
        }
        byte[] encoded = manifest.encode();
        byte[] plain = ByteBuffer.allocate(KEY_BYTES + encoded.length).put(key).put(encoded).array();
        byte[] sealed;
        try {
            sealed = metadataEncryption.encrypt(plain, manifest.transferId(),
                    manifest.sourceId(), manifest.destinationId());
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
        long bytes = manifest.ciphertextBytes() + sealed.length;
        long quota = FileStoragePolicy.load(settings).quotaBytes();
        try (var connection = database.getConnection(); var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
            try {
                if (direction == Direction.IN) {
                    try (var query = connection.prepareStatement("""
                            SELECT 1 FROM messages m WHERE m.message_id=? AND
                                (m.status='DELETED' OR (m.file_offer_record=1 AND NOT EXISTS (
                                    SELECT 1 FROM file_offers f WHERE f.transfer_id=m.message_id
                                        AND f.state='PENDING' AND f.delivered=0)))
                            """)) {
                        query.setString(1, manifest.transferId());
                        try (var row = query.executeQuery()) {
                            if (row.next())
                                throw new IOException("File offer is no longer available");
                        }
                    }
                }
                Usage usage = usage(connection, quota);
                long outstanding = usage.reservedBytes() - usage.storedBytes();
                try (var query = connection.createStatement();
                        var row = query.executeQuery(
                                "SELECT COALESCE(SUM(reserved_bytes-stored_bytes),0) FROM relay_reservations")) {
                    row.next();
                    outstanding = Math.addExact(outstanding, row.getLong(1));
                }
                if (usage.transfers() >= MAX_TRANSFERS || bytes > quota - usage.reservedBytes()
                        || !hasDiskSpace(bytes + outstanding)) {
                    throw new IOException("Insufficient local file storage capacity");
                }
                try (var insert = connection.prepareStatement("""
                        INSERT INTO file_spools(transfer_id,source_id,destination_id,direction,state,
                            sealed_metadata,reserved_bytes,stored_bytes) VALUES(?,?,?,?,?,?,?,?)
                        """)) {
                    insert.setString(1, manifest.transferId());
                    insert.setString(2, manifest.sourceId());
                    insert.setString(3, manifest.destinationId());
                    insert.setString(4, direction.name());
                    insert.setString(5, direction == Direction.IN ? State.RECEIVING.name() : State.PREPARING.name());
                    insert.setBytes(6, sealed);
                    insert.setLong(7, bytes);
                    insert.setLong(8, sealed.length);
                    insert.executeUpdate();
                }
                transaction.execute("COMMIT");
            } catch (IOException | SQLException | RuntimeException exception) {
                try {
                    transaction.execute("ROLLBACK");
                } catch (SQLException rollback) {
                    exception.addSuppressed(rollback);
                }
                throw exception;
            }
        }
    }

    private boolean hasDiskSpace(long bytes) throws IOException {
        Path parent = database.getDatabasePath().toAbsolutePath().getParent();
        return Files.getFileStore(parent).getUsableSpace() - FileStoragePolicy.DISK_RESERVE >= bytes;
    }

    public boolean append(String transferId, int index, byte[] ciphertext)
            throws SQLException, IOException, GeneralSecurityException {
        var operation = beginOperation(transferId);
        try {
            return append(transferId, index, ciphertext, false);
        } finally {
            operation.release();
        }
    }

    public boolean appendIncoming(String transferId, int index, byte[] ciphertext)
            throws SQLException, IOException, GeneralSecurityException {
        var operation = beginOperation(transferId);
        try {
            return append(transferId, index, ciphertext, true);
        } finally {
            operation.release();
        }
    }

    private boolean append(String transferId, int index, byte[] ciphertext, boolean requireAccepted)
            throws SQLException, IOException, GeneralSecurityException {
        var event = SQLiteOperationEvent.start("FileSpool.append");
        try {
            ensureOpen();
            Row row = requireRow(transferId);
            if (requireAccepted && row.direction() != Direction.IN)
                throw new SecurityException("Not an incoming file");
            if (ciphertext == null || ciphertext.length > FileManifest.CHUNK_BYTES + FileManifest.CHUNK_OVERHEAD) {
                throw new IllegalArgumentException("Invalid file chunk length");
            }
            ciphertext = ciphertext.clone();
            try (var secret = openSecret(transferId, row);
                    var cipher = new FileChunkCipher(secret.manifest(), secret.key())) {
                byte[] plaintext = cipher.decrypt(index, ciphertext);
                try {
                    byte[] existing;
                    try (var connection = database.getConnection()) {
                        existing = readChunk(connection, transferId, index);
                    }
                    if (existing != null) {
                        byte[] previous = cipher.decrypt(index, existing);
                        try {
                            if (!MessageDigest.isEqual(previous, plaintext)) {
                                throw new GeneralSecurityException("Conflicting file chunk");
                            }
                            return false;
                        } finally {
                            Arrays.fill(previous, (byte) 0);
                        }
                    }
                    if (row.state() == State.COMPLETE)
                        throw new GeneralSecurityException("Completed file has missing chunk");
                } finally {
                    Arrays.fill(plaintext, (byte) 0);
                }
            }
            try (var connection = database.getConnection(); var transaction = connection.createStatement()) {
                SQLiteOperationEvent.beginImmediate(transaction);
                try {
                    if (requireAccepted) {
                        try (var query = connection.prepareStatement("""
                                SELECT 1 FROM file_offers WHERE transfer_id=? AND destination_id=?
                                    AND state='ACCEPTED' AND delivered=0 AND source_paused=0 AND destination_paused=0
                                """)) {
                            query.setString(1, transferId);
                            query.setString(2, localId);
                            try (var allowed = query.executeQuery()) {
                                if (!allowed.next())
                                    throw new IOException("Incoming file is no longer active");
                            }
                        }
                    }
                    byte[] existing = readChunk(connection, transferId, index);
                    if (existing != null)
                        throw new SQLException("Concurrent file spool writer");
                    if (!hasDiskSpace(ciphertext.length))
                        throw new IOException("Insufficient free disk space");
                    try (var update = connection.prepareStatement("""
                            UPDATE file_spools SET stored_bytes=stored_bytes+?
                            WHERE transfer_id=? AND state<>'COMPLETE' AND stored_bytes+?<=reserved_bytes
                            """)) {
                        update.setInt(1, ciphertext.length);
                        update.setString(2, transferId);
                        update.setInt(3, ciphertext.length);
                        if (update.executeUpdate() != 1)
                            throw new SQLException("File reservation unavailable");
                    }
                    try (var insert = connection.prepareStatement("""
                            INSERT INTO file_spool_chunks(transfer_id,chunk_index,ciphertext) VALUES(?,?,?)
                            """)) {
                        insert.setString(1, transferId);
                        insert.setInt(2, index);
                        insert.setBytes(3, ciphertext);
                        insert.executeUpdate();
                    }
                    try (var progress = connection.prepareStatement("""
                            UPDATE file_offers SET last_progress_at=?
                            WHERE transfer_id=? AND destination_id=? AND state='ACCEPTED' AND delivered=0
                            """)) {
                        progress.setLong(1, System.currentTimeMillis());
                        progress.setString(2, transferId);
                        progress.setString(3, localId);
                        progress.executeUpdate();
                    }
                    transaction.execute("COMMIT");
                    return true;
                } catch (IOException | SQLException | RuntimeException exception) {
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

    public record IncomingChunk(int index, byte[] ciphertext) {
        public IncomingChunk {
            if (index < 0 || ciphertext == null
                    || ciphertext.length > FileManifest.CHUNK_BYTES + FileManifest.CHUNK_OVERHEAD)
                throw new IllegalArgumentException("Invalid incoming chunk");
            ciphertext = ciphertext.clone();
        }

        @Override
        public byte[] ciphertext() {
            return ciphertext.clone();
        }
    }

    public record IncomingBatch(int inserted, List<byte[]> proofs) {
    }

    public IncomingBatch appendDirectBatch(String transferId, String sourceId, long fileBytes,
            List<IncomingChunk> chunks) throws Exception {
        var event = SQLiteOperationEvent.start("FileSpool.appendDirectBatch");
        try {
            var operation = beginOperation(transferId);
            try {
                if (chunks == null || chunks.isEmpty() || chunks.size() > FileProgressStorage.DIRECT_WINDOW)
                    throw new IllegalArgumentException("Invalid incoming batch");
                try (var connection = database.getConnection(); var transaction = connection.createStatement()) {
                    SQLiteOperationEvent.beginImmediate(transaction);
                    try {
                        Row row = findRow(connection, transferId);
                        if (row == null || row.direction() != Direction.IN || !row.sourceId().equals(sourceId)
                                || !row.destinationId().equals(localId))
                            throw new SecurityException("Invalid incoming file");
                        try (var query = connection.prepareStatement("""
                                SELECT delivered,source_paused,destination_paused FROM file_offers
                                WHERE transfer_id=? AND source_id=? AND destination_id=? AND state='ACCEPTED'
                                """)) {
                            query.setString(1, transferId);
                            query.setString(2, sourceId);
                            query.setString(3, localId);
                            try (var state = query.executeQuery()) {
                                if (!state.next())
                                    throw new SecurityException("File not accepted");
                                if (state.getInt(1) == 0 && (state.getInt(2) != 0 || state.getInt(3) != 0)) {
                                    transaction.execute("ROLLBACK");
                                    return new IncomingBatch(0, List.of());
                                }
                                if (state.getInt(1) != 0 && row.state() != State.COMPLETE)
                                    throw new SecurityException("Delivered spool incomplete");
                            }
                        }
                        try (var secret = openSecret(transferId, row);
                                var cipher = new FileChunkCipher(secret.manifest(), secret.key())) {
                            var manifest = secret.manifest();
                            if (manifest.size() != fileBytes)
                                throw new SecurityException("File size mismatch");
                            var additions = new LinkedHashMap<Integer, byte[]>();
                            long stored = 0;
                            for (IncomingChunk chunk : chunks) {
                                byte[] encrypted = chunk.ciphertext();
                                byte[] plain = cipher.decrypt(chunk.index(), encrypted);
                                try {
                                    byte[] existing = additions.get(chunk.index());
                                    if (existing == null)
                                        existing = readChunk(connection, transferId, chunk.index());
                                    if (existing != null) {
                                        byte[] previous = cipher.decrypt(chunk.index(), existing);
                                        try {
                                            if (!MessageDigest.isEqual(previous, plain))
                                                throw new GeneralSecurityException("Conflicting file chunk");
                                        } finally {
                                            Arrays.fill(previous, (byte) 0);
                                        }
                                    } else {
                                        if (row.state() != State.RECEIVING)
                                            throw new GeneralSecurityException("Completed file has missing chunk");
                                        additions.put(chunk.index(), encrypted);
                                        stored += encrypted.length;
                                    }
                                } finally {
                                    Arrays.fill(plain, (byte) 0);
                                }
                            }
                            if (!additions.isEmpty()) {
                                if (!hasDiskSpace(stored))
                                    throw new IOException("Insufficient free disk space");
                                try (var update = connection.prepareStatement("""
                                        UPDATE file_spools SET stored_bytes=stored_bytes+?
                                        WHERE transfer_id=? AND direction='IN' AND state='RECEIVING'
                                            AND stored_bytes+?<=reserved_bytes
                                        """);
                                        var insert = connection.prepareStatement(
                                                """
                                                        INSERT INTO file_spool_chunks(transfer_id,chunk_index,ciphertext) VALUES(?,?,?)
                                                        """);
                                        var progress = connection.prepareStatement(
                                                """
                                                        UPDATE file_offers SET last_progress_at=?
                                                        WHERE transfer_id=? AND destination_id=? AND state='ACCEPTED' AND delivered=0
                                                        """)) {
                                    update.setLong(1, stored);
                                    update.setString(2, transferId);
                                    update.setLong(3, stored);
                                    if (update.executeUpdate() != 1)
                                        throw new SQLException("File reservation unavailable");
                                    for (var entry : additions.entrySet()) {
                                        insert.setString(1, transferId);
                                        insert.setInt(2, entry.getKey());
                                        insert.setBytes(3, entry.getValue());
                                        if (insert.executeUpdate() != 1)
                                            throw new SQLException("File chunk not stored");
                                    }
                                    progress.setLong(1, System.currentTimeMillis());
                                    progress.setString(2, transferId);
                                    progress.setString(3, localId);
                                    if (progress.executeUpdate() != 1)
                                        throw new SQLException("Incoming file no longer active");
                                }
                            }
                            var proofs = new ArrayList<byte[]>(chunks.size());
                            for (IncomingChunk chunk : chunks)
                                proofs.add(FileProof.create(manifest, secret.key(), true, chunk.index()));
                            transaction.execute("COMMIT");
                            return new IncomingBatch(additions.size(), List.copyOf(proofs));
                        }
                    } catch (Exception exception) {
                        try {
                            transaction.execute("ROLLBACK");
                        } catch (SQLException rollback) {
                            exception.addSuppressed(rollback);
                        }
                        throw exception;
                    }
                }
            } finally {
                operation.release();
            }
        } finally {
            event.commit();
        }
    }

    public BitSet receivedChunks(String transferId) throws SQLException {
        var operation = beginOperation(transferId);
        try {
            return receivedChunksLocked(transferId);
        } finally {
            operation.release();
        }
    }

    private BitSet receivedChunksLocked(String transferId) throws SQLException {
        requireRow(transferId);
        var bits = new BitSet();
        try (var connection = database.getConnection();
                var query = connection.prepareStatement(
                        "SELECT chunk_index FROM file_spool_chunks WHERE transfer_id=?")) {
            query.setString(1, transferId);
            try (var result = query.executeQuery()) {
                while (result.next())
                    bits.set(result.getInt(1));
            }
        }
        return bits;
    }

    public Optional<Snapshot> snapshot(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        var operation = beginOperation(transferId);
        try {
            Row row = findRow(transferId);
            if (row == null)
                return Optional.empty();
            try (var secret = openSecret(transferId, row)) {
                int received = receivedChunksLocked(transferId).cardinality();
                long confirmed = row.stored() - row.metadata().length - (long) received * FileManifest.CHUNK_OVERHEAD;
                return Optional.<Snapshot>of(new Snapshot(secret.manifest(), row.direction(), row.state(),
                        row.reserved(), row.stored(), received, confirmed, row.completedAt(), row.exportedAt()));
            }
        } finally {
            operation.release();
        }
    }

    public byte[] readCiphertext(String transferId, int index)
            throws SQLException, IOException, GeneralSecurityException {
        return readCiphertextBatch(transferId, index, 1).getFirst();
    }

    public List<byte[]> readCiphertextBatch(String transferId, int first, int count)
            throws SQLException, IOException, GeneralSecurityException {
        var event = SQLiteOperationEvent.start("FileSpool.readCiphertextBatch");
        try {
            var operation = beginOperation(transferId);
            try {
                if (first < 0 || count < 1 || count > FileProgressStorage.DIRECT_WINDOW)
                    throw new IllegalArgumentException("Invalid file chunk batch");
                try (var connection = database.getConnection()) {
                    Row row = findRow(connection, transferId);
                    if (row == null)
                        throw new IllegalArgumentException("Unknown file transfer");
                    try (var secret = openSecret(transferId, row)) {
                        if (first > secret.manifest().chunkCount() - count)
                            throw new IllegalArgumentException("Invalid file chunk index");
                    }
                    var chunks = new ArrayList<byte[]>(count);
                    try (var query = connection.prepareStatement("""
                            SELECT chunk_index,ciphertext FROM file_spool_chunks
                            WHERE transfer_id=? AND chunk_index>=? AND chunk_index<?
                            ORDER BY chunk_index
                            """)) {
                        query.setString(1, transferId);
                        query.setInt(2, first);
                        query.setInt(3, first + count);
                        try (var result = query.executeQuery()) {
                            while (result.next()) {
                                if (result.getInt(1) != first + chunks.size())
                                    throw new EOFException("Missing file chunk");
                                chunks.add(result.getBytes(2));
                            }
                        }
                    }
                    if (chunks.size() != count)
                        throw new EOFException("Missing file chunk");
                    return List.copyOf(chunks);
                }
            } finally {
                operation.release();
            }
        } finally {
            event.commit();
        }
    }

    public byte[] copyFileKey(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        var operation = beginOperation(transferId);
        try {
            try (var secret = openSecret(transferId, requireRow(transferId))) {
                return secret.key().clone();
            }
        } finally {
            operation.release();
        }
    }

    public void complete(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        var operation = beginOperation(transferId);
        try {
            complete(transferId, FileWorkProgress.NONE);
        } finally {
            operation.release();
        }
    }

    private void complete(String transferId, FileWorkProgress progress)
            throws SQLException, IOException, GeneralSecurityException {
        ensureOpen();
        Row row = requireRow(transferId);
        if (row.state() == State.COMPLETE)
            return;
        try (var secret = openSecret(transferId, row)) {
            if (row.stored() != row.reserved()
                    || receivedChunksLocked(transferId).cardinality() != secret.manifest().chunkCount()) {
                throw new IOException("Incomplete file");
            }
            streamVerified(transferId, secret, OutputStream.nullOutputStream(), progress, Phase.VERIFYING);
        }
        try (var connection = database.getConnection();
                var update = connection.prepareStatement("""
                        UPDATE file_spools SET state='COMPLETE',completed_at=?
                        WHERE transfer_id=? AND state<>'COMPLETE' AND stored_bytes=reserved_bytes
                        """)) {
            update.setLong(1, System.currentTimeMillis());
            update.setString(2, transferId);
            if (update.executeUpdate() != 1)
                throw new SQLException("File completion failed");
        }
    }

    public byte[] previewImage(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        return previewImage(transferId, 768);
    }

    public byte[] previewImage(String transferId, int maxEdge)
            throws SQLException, IOException, GeneralSecurityException {
        var operation = beginOperation(transferId);
        try {
            Row row = requireRow(transferId);
            if (row.state() != State.COMPLETE)
                throw new IOException("File is incomplete");
            try (var secret = openSecret(transferId, row)) {
                var manifest = secret.manifest();
                if (!("image/png".equals(manifest.mediaType()) || "image/jpeg".equals(manifest.mediaType()))
                        || manifest.size() <= 0
                        || manifest.size() > ImageCompression.MAX_INPUT_BYTES)
                    throw new IOException("Unsupported preview");
                byte[] plain = new byte[(int) manifest.size()];
                try {
                    var output = new OutputStream() {
                        private int position;

                        @Override
                        public void write(int value) throws IOException {
                            if (position == plain.length)
                                throw new EOFException("Image exceeds declared size");
                            plain[position++] = (byte) value;
                        }

                        @Override
                        public void write(byte[] bytes, int offset, int length) throws IOException {
                            if (length > plain.length - position)
                                throw new EOFException("Image exceeds declared size");
                            System.arraycopy(bytes, offset, plain, position, length);
                            position += length;
                        }
                    };
                    streamVerified(transferId, secret, output, FileWorkProgress.NONE, Phase.VERIFYING);
                    return ImageCompression.preview(plain, maxEdge);
                } finally {
                    Arrays.fill(plain, (byte) 0);
                }
            }
        } finally {
            operation.release();
        }
    }

    public void verifyComplete(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        var operation = beginOperation(transferId);
        try {
            Row row = requireRow(transferId);
            if (row.state() != State.COMPLETE)
                throw new IOException("File is incomplete");
            try (var secret = openSecret(transferId, row)) {
                if (row.stored() != row.reserved()
                        || receivedChunksLocked(transferId).cardinality() != secret.manifest().chunkCount()) {
                    throw new IOException("Incomplete file");
                }
                streamVerified(transferId, secret, OutputStream.nullOutputStream(),
                        FileWorkProgress.NONE, Phase.VERIFYING);
            }
        } finally {
            operation.release();
        }
    }

    public void export(String transferId, Path destination)
            throws SQLException, IOException, GeneralSecurityException {
        export(transferId, destination, FileWorkProgress.NONE);
    }

    public void export(String transferId, Path destination, FileWorkProgress progress)
            throws SQLException, IOException, GeneralSecurityException {
        var operation = beginOperation(transferId);
        try {
            Objects.requireNonNull(progress);
            Row row = requireRow(transferId);
            if (row.state() != State.COMPLETE)
                throw new IOException("File is incomplete");
            boolean created = false;
            try (var secret = openSecret(transferId, row)) {
                OutputStream output = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE);
                created = true;
                try (output) {
                    streamVerified(transferId, secret, output, progress, Phase.EXPORTING);
                }
                try (var connection = database.getConnection();
                        var update = connection.prepareStatement("""
                                UPDATE file_spools SET exported_at=?
                                WHERE transfer_id=? AND state='COMPLETE'
                                """)) {
                    update.setLong(1, System.currentTimeMillis());
                    update.setString(2, transferId);
                    if (update.executeUpdate() != 1)
                        throw new SQLException("File export state unavailable");
                }
            } catch (SQLException | IOException | GeneralSecurityException | RuntimeException exception) {
                if (created) {
                    try {
                        Files.deleteIfExists(destination);
                    } catch (IOException cleanup) {
                        exception.addSuppressed(cleanup);
                    }
                }
                throw exception;
            }
        } finally {
            operation.release();
        }
    }

    private void streamVerified(String transferId, Secret secret, OutputStream output,
            FileWorkProgress progress, Phase phase) throws SQLException, IOException, GeneralSecurityException {
        long size = secret.manifest().size(), done = 0;
        int chunkCount = secret.manifest().chunkCount();
        int index = 0;
        FileWorkProgress.report(progress, phase, 0, size);
        var hash = MessageDigest.getInstance("SHA-256");
        try (var connection = database.getConnection();
                var cipher = new FileChunkCipher(secret.manifest(), secret.key());
                var query = connection.prepareStatement("""
                        SELECT chunk_index,ciphertext FROM file_spool_chunks
                        WHERE transfer_id=? AND chunk_index>=?
                        ORDER BY chunk_index LIMIT ?
                        """)) {
            query.setString(1, transferId);
            query.setInt(3, VERIFICATION_BATCH);
            while (true) {
                var batch = new ArrayList<byte[]>(VERIFICATION_BATCH);
                query.setInt(2, index);
                // Close the read cursor before decrypting, writing or reporting progress.
                // The caller holds the transfer lock; SQLite can commit unrelated writes
                // between batches.
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        int expected = index + batch.size();
                        if (expected >= chunkCount)
                            throw new GeneralSecurityException("Unexpected file chunk");
                        if (rows.getInt(1) != expected)
                            throw new EOFException("Missing file chunk");
                        batch.add(rows.getBytes(2));
                    }
                }
                for (byte[] ciphertext : batch) {
                    byte[] plain = cipher.decrypt(index, ciphertext);
                    try {
                        hash.update(plain);
                        output.write(plain);
                        done += plain.length;
                        FileWorkProgress.report(progress, phase, done, size);
                    } finally {
                        Arrays.fill(plain, (byte) 0);
                    }
                    index++;
                }
                if (batch.size() < VERIFICATION_BATCH)
                    break;
            }
        }
        if (index != chunkCount)
            throw new EOFException("Missing file chunk");
        if (!MessageDigest.isEqual(hash.digest(), HexFormat.of().parseHex(secret.manifest().sha256()))) {
            throw new GeneralSecurityException("File hash mismatch");
        }
        FileWorkProgress.report(progress, phase, done, size);
    }

    private byte[] readChunk(Connection connection, String id, int index) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT ciphertext FROM file_spool_chunks WHERE transfer_id=? AND chunk_index=?
                """)) {
            query.setString(1, id);
            query.setInt(2, index);
            try (var result = query.executeQuery()) {
                return result.next() ? result.getBytes(1) : null;
            }
        }
    }

    private Row findRow(String id) throws SQLException {
        try (var connection = database.getConnection()) {
            return findRow(connection, id);
        }
    }

    private Row findRow(Connection connection, String id) throws SQLException {
        if (id == null || !CanonicalUuid.matchesParsed(id)) {
            throw new IllegalArgumentException("Invalid transfer ID");
        }
        try (var query = connection.prepareStatement("""
                SELECT source_id,destination_id,direction,state,sealed_metadata,
                    reserved_bytes,stored_bytes,completed_at,exported_at FROM file_spools WHERE transfer_id=?
                """)) {
            query.setString(1, id);
            try (var result = query.executeQuery()) {
                if (!result.next())
                    return null;
                return new Row(result.getString(1), result.getString(2), Direction.valueOf(result.getString(3)),
                        State.valueOf(result.getString(4)), result.getBytes(5), result.getLong(6),
                        result.getLong(7), result.getLong(8), result.getLong(9));
            }
        }
    }

    private Row requireRow(String id) throws SQLException {
        Row row = findRow(id);
        if (row == null)
            throw new IllegalArgumentException("Unknown file transfer");
        return row;
    }

    private Secret openSecret(String id, Row row) throws IOException, GeneralSecurityException {
        if (!(row.direction() == Direction.OUT ? row.sourceId() : row.destinationId()).equals(localId)) {
            throw new GeneralSecurityException("File spool belongs to another identity");
        }
        byte[] plain = metadataEncryption.decrypt(row.metadata(), id, row.sourceId(), row.destinationId());
        try {
            if (plain.length <= KEY_BYTES)
                throw new GeneralSecurityException("Invalid file metadata");
            var manifest = FileManifest.decode(Arrays.copyOfRange(plain, KEY_BYTES, plain.length));
            if (!id.equals(manifest.transferId()) || !row.sourceId().equals(manifest.sourceId())
                    || !row.destinationId().equals(manifest.destinationId())) {
                throw new GeneralSecurityException("File metadata mismatch");
            }
            return new Secret(manifest, Arrays.copyOf(plain, KEY_BYTES));
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    public boolean discard(String transferId) throws SQLException {
        var operation = beginOperation(transferId);
        try {
            return discardLocked(transferId);
        } finally {
            operation.release();
        }
    }

    private boolean discardLocked(String transferId) throws SQLException {
        Row row = findRow(transferId);
        if (row == null)
            return false;
        if (!(row.direction() == Direction.OUT ? row.sourceId() : row.destinationId()).equals(localId)) {
            throw new SecurityException("File spool belongs to another identity");
        }
        try (var connection = database.getConnection();
                var delete = connection.prepareStatement("DELETE FROM file_spools WHERE transfer_id=?")) {
            delete.setString(1, transferId);
            return delete.executeUpdate() == 1;
        }
    }

    public int discardTerminalTransfers() throws SQLException {
        requireExternalOperation();
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            ensureOpen();
            try (var connection = database.getConnection();
                    var delete = connection.prepareStatement(
                            """
                                    DELETE FROM file_spools WHERE exported_at IS NULL
                                        AND ((direction='OUT' AND source_id=?) OR (direction='IN' AND destination_id=?))
                                        AND EXISTS (SELECT 1 FROM file_offers f WHERE f.transfer_id=file_spools.transfer_id
                                            AND f.source_id=file_spools.source_id AND f.destination_id=file_spools.destination_id
                                            AND f.state IN ('REJECTED','CANCELLED','EXPIRED') AND f.delivered=0)
                                    """)) {
                delete.setString(1, localId);
                delete.setString(2, localId);
                return delete.executeUpdate();
            }
        } finally {
            lock.unlock();
        }
    }

    public record Cleanup(long transfers, long releasedBytes) {
    }

    public Cleanup cleanDelivered(long completedBefore, boolean includeUnexported, boolean confirmed)
            throws SQLException {
        requireExternalOperation();
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            ensureOpen();
            if (!confirmed || completedBefore < 0)
                throw new IllegalArgumentException("Invalid or unconfirmed storage cleanup");
            String filter = """
                    state='COMPLETE' AND completed_at<=?
                        AND ((direction='OUT' AND source_id=?) OR (direction='IN' AND destination_id=?))
                        AND (?=1 OR exported_at IS NOT NULL)
                        AND EXISTS (SELECT 1 FROM file_offers f JOIN messages m ON m.message_id=f.transfer_id
                            WHERE f.transfer_id=file_spools.transfer_id AND f.source_id=file_spools.source_id
                                AND f.destination_id=file_spools.destination_id AND f.delivered=1
                                AND m.attachment_metadata IS NOT NULL AND m.status<>'DELETED')
                    """;
            try (var c = database.getConnection(); var transaction = c.createStatement()) {
                transaction.execute("BEGIN IMMEDIATE");
                try {
                    long count, bytes;
                    try (var q = c.prepareStatement(
                            "SELECT COUNT(*),COALESCE(SUM(stored_bytes),0) FROM file_spools WHERE " + filter)) {
                        q.setLong(1, completedBefore);
                        q.setString(2, localId);
                        q.setString(3, localId);
                        q.setInt(4, includeUnexported ? 1 : 0);
                        try (var rows = q.executeQuery()) {
                            rows.next();
                            count = rows.getLong(1);
                            bytes = rows.getLong(2);
                        }
                    }
                    try (var q = c.prepareStatement("DELETE FROM file_spools WHERE " + filter)) {
                        q.setLong(1, completedBefore);
                        q.setString(2, localId);
                        q.setString(3, localId);
                        q.setInt(4, includeUnexported ? 1 : 0);
                        if (q.executeUpdate() != count)
                            throw new SQLException("Storage cleanup changed concurrently");
                    }
                    transaction.execute("COMMIT");
                    return new Cleanup(count, bytes);
                } catch (SQLException | RuntimeException e) {
                    try {
                        transaction.execute("ROLLBACK");
                    } catch (SQLException rollback) {
                        e.addSuppressed(rollback);
                    }
                    throw e;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    public int cleanupExpired(long now) throws SQLException {
        requireExternalOperation();
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            ensureOpen();
            long retention = FileStoragePolicy.load(settings).retentionMillis();
            if (retention == 0)
                return 0;
            try (var connection = database.getConnection();
                    var delete = connection.prepareStatement(
                            """
                                    DELETE FROM file_spools WHERE state='COMPLETE' AND exported_at IS NULL AND completed_at<=?
                                        AND ((direction='IN' AND destination_id=?
                                            AND NOT EXISTS (SELECT 1 FROM file_offers f WHERE f.transfer_id=file_spools.transfer_id
                                                AND f.delivered=0 AND f.state IN ('PENDING','ACCEPTED')))
                                            OR (direction='OUT' AND source_id=? AND EXISTS (SELECT 1 FROM file_offers f
                                                WHERE f.transfer_id=file_spools.transfer_id AND f.delivered=1)))
                                    """)) {
                delete.setLong(1, now - retention);
                delete.setString(2, localId);
                delete.setString(3, localId);
                return delete.executeUpdate();
            }
        } finally {
            lock.unlock();
        }
    }

    public int discardInterruptedPreparations() throws SQLException {
        requireExternalOperation();
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            ensureOpen();
            try (var connection = database.getConnection();
                    var delete = connection.prepareStatement("""
                            DELETE FROM file_spools WHERE direction='OUT' AND source_id=? AND state='PREPARING'
                            """)) {
                delete.setString(1, localId);
                return delete.executeUpdate();
            }
        } finally {
            lock.unlock();
        }
    }

    public int discardUnpublishedOutgoing() throws SQLException {
        requireExternalOperation();
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            ensureOpen();
            try (var connection = database.getConnection();
                    var delete = connection.prepareStatement("""
                            DELETE FROM file_spools WHERE direction='OUT' AND source_id=?
                                AND NOT EXISTS (SELECT 1 FROM file_offers
                                    WHERE file_offers.transfer_id=file_spools.transfer_id)
                            """)) {
                delete.setString(1, localId);
                return delete.executeUpdate();
            }
        } finally {
            lock.unlock();
        }
    }

    private void ensureOpen() {
        if (closed)
            throw new IllegalStateException("File spool is closed");
    }

    @Override
    public void close() {
        requireExternalOperation();
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            closed = true;
            metadataEncryption.close();
        } finally {
            lock.unlock();
        }
    }
}
