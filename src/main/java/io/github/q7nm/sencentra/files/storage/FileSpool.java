package io.github.q7nm.sencentra.files.storage;

import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.crypto.FileProof;
import io.github.q7nm.sencentra.files.image.ImageCompression;

import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.model.FileWorkProgress.Phase;

import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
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
import java.util.Arrays;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

public final class FileSpool implements AutoCloseable {

    private static final int KEY_BYTES = 32;
    private static final int MAX_TRANSFERS = 1024;
    private static final int PREPARATION_BATCH = 16;
    private final DatabaseManager database;
    private final SettingsStorage settings;
    private final String localId;
    private final HistoryEncryptionService metadataEncryption;
    private boolean closed;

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
        if (localId == null || !localId.matches("[0-9a-f]{64}")) {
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

    public synchronized FileStoragePolicy policy() throws SQLException {
        ensureOpen();
        return FileStoragePolicy.load(settings);
    }

    public synchronized void setPolicy(FileStoragePolicy policy) throws SQLException {
        ensureOpen();
        Objects.requireNonNull(policy).save(settings);
    }

    public synchronized Usage usage() throws SQLException {
        ensureOpen();
        long quota = policy().quotaBytes();
        try (var connection = database.getConnection()) {
            return usage(connection, quota);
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

    public synchronized FileManifest prepareOutgoing(Path source, String destinationId, String mediaType)
            throws IOException, GeneralSecurityException, SQLException {
        return prepareOutgoing(source, destinationId, mediaType, FileWorkProgress.NONE);
    }

    public synchronized FileManifest prepareOutgoing(Path source, String destinationId, String mediaType,
            FileWorkProgress progress)
            throws IOException, GeneralSecurityException, SQLException {
        ensureOpen();
        Objects.requireNonNull(progress);
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Source must be a regular file");
        }
        return prepareOutgoing(source.getFileName().toString(), Files.size(source), destinationId, mediaType,
                () -> Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS), progress);
    }

    public synchronized FileManifest prepareOutgoing(byte[] source, String fileName, String destinationId,
            String mediaType)
            throws IOException, GeneralSecurityException, SQLException {
        return prepareOutgoing(source, fileName, destinationId, mediaType, FileWorkProgress.NONE);
    }

    public synchronized FileManifest prepareOutgoing(byte[] source, String fileName, String destinationId,
            String mediaType,
            FileWorkProgress progress) throws IOException, GeneralSecurityException, SQLException {
        ensureOpen();
        Objects.requireNonNull(source);
        Objects.requireNonNull(progress);
        return prepareOutgoing(fileName, source.length, destinationId, mediaType,
                () -> new ByteArrayInputStream(source), progress);
    }

    @FunctionalInterface
    private interface SourceInput {
        InputStream open() throws IOException;
    }

    private FileManifest prepareOutgoing(String fileName, long size, String destinationId, String mediaType,
            SourceInput source,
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
        FileManifest manifest = new FileManifest(UUID.randomUUID().toString(), localId, destinationId,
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
                    discard(manifest.transferId());
                } catch (SQLException cleanup) {
                    exception.addSuppressed(cleanup);
                }
            }
            throw exception;
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    public synchronized FileManifest copyOutgoing(String originalId, String destinationId, FileWorkProgress progress)
            throws SQLException, IOException, GeneralSecurityException {
        ensureOpen();
        Objects.requireNonNull(progress);
        var row = requireRow(originalId);
        if (row.state() != State.COMPLETE)
            throw new IOException("Original file is incomplete");
        try (var original = openSecret(originalId, row)) {
            var source = original.manifest();
            var manifest = new FileManifest(UUID.randomUUID().toString(), localId, destinationId,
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
                        discard(manifest.transferId());
                    } catch (SQLException cleanup) {
                        e.addSuppressed(cleanup);
                    }
                throw e;
            } finally {
                Arrays.fill(key, (byte) 0);
            }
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

    public synchronized Optional<FileManifest> outgoingManifest(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        return liveManifest(transferId, Direction.OUT);
    }

    public synchronized Optional<FileManifest> incomingManifest(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        return liveManifest(transferId, Direction.IN);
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

    public synchronized void acceptIncoming(FileManifest manifest, byte[] key)
            throws IOException, GeneralSecurityException, SQLException {
        ensureOpen();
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
        long quota = policy().quotaBytes();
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

    public synchronized boolean append(String transferId, int index, byte[] ciphertext)
            throws SQLException, IOException, GeneralSecurityException {
        return append(transferId, index, ciphertext, false);
    }

    public synchronized boolean appendIncoming(String transferId, int index, byte[] ciphertext)
            throws SQLException, IOException, GeneralSecurityException {
        return append(transferId, index, ciphertext, true);
    }

    private boolean append(String transferId, int index, byte[] ciphertext, boolean requireAccepted)
            throws SQLException, IOException, GeneralSecurityException {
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
            transaction.execute("BEGIN IMMEDIATE");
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

    public synchronized IncomingBatch appendDirectBatch(String transferId, String sourceId, long fileBytes,
            List<IncomingChunk> chunks) throws Exception {
        ensureOpen();
        if (chunks == null || chunks.isEmpty() || chunks.size() > FileProgressStorage.DIRECT_WINDOW)
            throw new IllegalArgumentException("Invalid incoming batch");
        try (var connection = database.getConnection(); var transaction = connection.createStatement()) {
            transaction.execute("BEGIN IMMEDIATE");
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
                                var insert = connection.prepareStatement("""
                                        INSERT INTO file_spool_chunks(transfer_id,chunk_index,ciphertext) VALUES(?,?,?)
                                        """);
                                var progress = connection.prepareStatement("""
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
    }

    public synchronized BitSet receivedChunks(String transferId) throws SQLException {
        ensureOpen();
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

    public synchronized Optional<Snapshot> snapshot(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        ensureOpen();
        Row row = findRow(transferId);
        if (row == null)
            return Optional.empty();
        try (var secret = openSecret(transferId, row)) {
            int received = receivedChunks(transferId).cardinality();
            long confirmed = row.stored() - row.metadata().length - (long) received * FileManifest.CHUNK_OVERHEAD;
            return Optional.<Snapshot>of(new Snapshot(secret.manifest(), row.direction(), row.state(),
                    row.reserved(), row.stored(), received, confirmed, row.completedAt(), row.exportedAt()));
        }
    }

    public synchronized byte[] readCiphertext(String transferId, int index)
            throws SQLException, IOException, GeneralSecurityException {
        return readCiphertextBatch(transferId, index, 1).getFirst();
    }

    public synchronized List<byte[]> readCiphertextBatch(String transferId, int first, int count)
            throws SQLException, IOException, GeneralSecurityException {
        ensureOpen();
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
    }

    public synchronized byte[] copyFileKey(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        ensureOpen();
        try (var secret = openSecret(transferId, requireRow(transferId))) {
            return secret.key().clone();
        }
    }

    public synchronized void complete(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        complete(transferId, FileWorkProgress.NONE);
    }

    private void complete(String transferId, FileWorkProgress progress)
            throws SQLException, IOException, GeneralSecurityException {
        ensureOpen();
        Row row = requireRow(transferId);
        if (row.state() == State.COMPLETE)
            return;
        try (var secret = openSecret(transferId, row)) {
            if (row.stored() != row.reserved()
                    || receivedChunks(transferId).cardinality() != secret.manifest().chunkCount()) {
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

    public synchronized byte[] previewImage(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        return previewImage(transferId, 768);
    }

    public synchronized byte[] previewImage(String transferId, int maxEdge)
            throws SQLException, IOException, GeneralSecurityException {
        ensureOpen();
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
    }

    public synchronized void verifyComplete(String transferId)
            throws SQLException, IOException, GeneralSecurityException {
        ensureOpen();
        Row row = requireRow(transferId);
        if (row.state() != State.COMPLETE)
            throw new IOException("File is incomplete");
        try (var secret = openSecret(transferId, row)) {
            if (row.stored() != row.reserved()
                    || receivedChunks(transferId).cardinality() != secret.manifest().chunkCount()) {
                throw new IOException("Incomplete file");
            }
            streamVerified(transferId, secret, OutputStream.nullOutputStream(),
                    FileWorkProgress.NONE, Phase.VERIFYING);
        }
    }

    public synchronized void export(String transferId, Path destination)
            throws SQLException, IOException, GeneralSecurityException {
        export(transferId, destination, FileWorkProgress.NONE);
    }

    public synchronized void export(String transferId, Path destination, FileWorkProgress progress)
            throws SQLException, IOException, GeneralSecurityException {
        ensureOpen();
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
    }

    private void streamVerified(String transferId, Secret secret, OutputStream output,
            FileWorkProgress progress, Phase phase) throws SQLException, IOException, GeneralSecurityException {
        long size = secret.manifest().size(), done = 0;
        FileWorkProgress.report(progress, phase, 0, size);
        var hash = MessageDigest.getInstance("SHA-256");
        try (var connection = database.getConnection();
                var cipher = new FileChunkCipher(secret.manifest(), secret.key());
                var query = connection.prepareStatement(
                        "SELECT chunk_index,ciphertext FROM file_spool_chunks WHERE transfer_id=? ORDER BY chunk_index")) {
            query.setString(1, transferId);
            try (var rows = query.executeQuery()) {
                for (int index = 0; index < secret.manifest().chunkCount(); index++) {
                    if (!rows.next() || rows.getInt(1) != index)
                        throw new EOFException("Missing file chunk");
                    byte[] ciphertext = rows.getBytes(2);
                    byte[] plain = cipher.decrypt(index, ciphertext);
                    try {
                        hash.update(plain);
                        output.write(plain);
                        done += plain.length;
                        FileWorkProgress.report(progress, phase, done, size);
                    } finally {
                        Arrays.fill(plain, (byte) 0);
                    }
                }
                if (rows.next())
                    throw new GeneralSecurityException("Unexpected file chunk");
            }
        }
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
        if (id == null || !UUID.fromString(id).toString().equals(id)) {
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

    public synchronized boolean discard(String transferId) throws SQLException {
        ensureOpen();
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

    public synchronized int discardTerminalTransfers() throws SQLException {
        ensureOpen();
        try (var connection = database.getConnection();
                var delete = connection.prepareStatement("""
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
    }

    public record Cleanup(long transfers, long releasedBytes) {
    }

    public synchronized Cleanup cleanDelivered(long completedBefore, boolean includeUnexported, boolean confirmed)
            throws SQLException {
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
    }

    public synchronized int cleanupExpired(long now) throws SQLException {
        ensureOpen();
        long retention = policy().retentionMillis();
        if (retention == 0)
            return 0;
        try (var connection = database.getConnection();
                var delete = connection.prepareStatement("""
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
    }

    public synchronized int discardInterruptedPreparations() throws SQLException {
        ensureOpen();
        try (var connection = database.getConnection();
                var delete = connection.prepareStatement("""
                        DELETE FROM file_spools WHERE direction='OUT' AND source_id=? AND state='PREPARING'
                        """)) {
            delete.setString(1, localId);
            return delete.executeUpdate();
        }
    }

    public synchronized int discardUnpublishedOutgoing() throws SQLException {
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
    }

    private void ensureOpen() {
        if (closed)
            throw new IllegalStateException("File spool is closed");
    }

    @Override
    public synchronized void close() {
        closed = true;
        metadataEncryption.close();
    }
}
