package io.github.q7nm.sencentra.files.offline;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.identity.NodeIdentity;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public record FileShardHeader(String transferId, String reservationId, String sourceId,
        String destinationId, String relayId, Range range, long createdAt, long expiresAt,
        byte[] ciphertextHash, byte[] senderKey, byte[] signature) {

    private static final int MAGIC = 0x53534831;
    static final int KEY_BYTES = 44, SIGNATURE_BYTES = 64, HASH_BYTES = 32;
    public static final int ENCODED_BYTES = 304;
    public static final int MAX_CHUNKS = 16;
    public static final long DEFAULT_RETENTION = TimeUnit.HOURS.toMillis(24);
    public static final long MAX_RETENTION = TimeUnit.DAYS.toMillis(7);
    private static final long CLOCK_TOLERANCE = TimeUnit.MINUTES.toMillis(5);

    public record Range(long fileBytes, int firstChunk, int chunkCount) {

        public Range {
            if (fileBytes <= 0 || fileBytes > FileManifest.MAX_FILE_BYTES
                    || firstChunk < 0 || chunkCount < 1 || chunkCount > MAX_CHUNKS
                    || (long) firstChunk + chunkCount > (fileBytes + FileManifest.CHUNK_BYTES - 1)
                            / FileManifest.CHUNK_BYTES) {
                throw new IllegalArgumentException("Invalid file shard range");
            }
        }

        public int endExclusive() {
            return firstChunk + chunkCount;
        }

        public int ciphertextBytes(int index) {
            if (index < firstChunk || index >= endExclusive()) {
                throw new IllegalArgumentException("Chunk outside shard range");
            }
            return (int) Math.min(FileManifest.CHUNK_BYTES, fileBytes - (long) index * FileManifest.CHUNK_BYTES)
                    + FileManifest.CHUNK_OVERHEAD;
        }

        public long ciphertextBytes() {
            return Math.min(fileBytes, (long) endExclusive() * FileManifest.CHUNK_BYTES)
                    - (long) firstChunk * FileManifest.CHUNK_BYTES
                    + (long) chunkCount * FileManifest.CHUNK_OVERHEAD;
        }

        public long objectBytes() {
            return ENCODED_BYTES + ciphertextBytes();
        }

        public int objectChunks() {
            return 1 + chunkCount;
        }
    }

    public FileShardHeader {
        validateUuid(transferId);
        validateUuid(reservationId);
        validateId(sourceId);
        validateId(destinationId);
        validateId(relayId);
        Objects.requireNonNull(range);
        if (sourceId.equals(destinationId) || sourceId.equals(relayId) || destinationId.equals(relayId)
                || transferId.equals(reservationId) || createdAt <= 0 || expiresAt <= createdAt
                || expiresAt - createdAt > MAX_RETENTION) {
            throw new IllegalArgumentException("Invalid file shard context");
        }
        ciphertextHash = copy(ciphertextHash, HASH_BYTES);
        senderKey = copy(senderKey, KEY_BYTES);
        signature = copy(signature, SIGNATURE_BYTES);
    }

    @Override
    public byte[] ciphertextHash() {
        return ciphertextHash.clone();
    }

    @Override
    public byte[] senderKey() {
        return senderKey.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }

    public static FileShardHeader create(NodeIdentity sender, FileManifest manifest, String reservationId,
            String relayId, Range range, long createdAt, long expiresAt, byte[] ciphertextHash)
            throws GeneralSecurityException {
        if (!sender.nodeId().equals(manifest.sourceId()) || range.fileBytes() != manifest.size()) {
            throw new GeneralSecurityException("Shard does not match sender or file");
        }
        var unsigned = new FileShardHeader(manifest.transferId(), reservationId, manifest.sourceId(),
                manifest.destinationId(), relayId, range, createdAt, expiresAt, ciphertextHash,
                sender.keyPair().getPublic().getEncoded(), new byte[SIGNATURE_BYTES]);
        var signed = new FileShardHeader(unsigned.transferId, unsigned.reservationId, unsigned.sourceId,
                unsigned.destinationId, unsigned.relayId, range, createdAt, expiresAt, unsigned.ciphertextHash,
                unsigned.senderKey, sign(sender, unsigned.signedData()));
        signed.verify();
        return signed;
    }

    public void verify() throws GeneralSecurityException {
        verifySignature(sourceId, senderKey, signedData(), signature);
    }

    public void verifyFor(FileManifest manifest, String expectedRelay, String expectedReservation,
            long now) throws GeneralSecurityException {
        verify();
        if (!transferId.equals(manifest.transferId()) || !sourceId.equals(manifest.sourceId())
                || !destinationId.equals(manifest.destinationId()) || range.fileBytes() != manifest.size()
                || !relayId.equals(expectedRelay) || !reservationId.equals(expectedReservation)
                || now <= 0 || expiresAt <= now || (createdAt > now && createdAt - now > CLOCK_TOLERANCE)) {
            throw new GeneralSecurityException("Shard context or lifetime mismatch");
        }
    }

    public boolean matchesObject(long bytes, int chunks) {
        return bytes == range.objectBytes() && chunks == range.objectChunks();
    }

    private byte[] signedData() {
        var buffer = ByteBuffer.allocate(ENCODED_BYTES - SIGNATURE_BYTES).putInt(MAGIC);
        putUuid(buffer, transferId);
        putUuid(buffer, reservationId);
        buffer.put(HexFormat.of().parseHex(sourceId)).put(HexFormat.of().parseHex(destinationId))
                .put(HexFormat.of().parseHex(relayId)).putLong(range.fileBytes())
                .putInt(range.firstChunk()).putInt(range.chunkCount()).putLong(createdAt).putLong(expiresAt)
                .put(ciphertextHash).put(senderKey);
        return buffer.array();
    }

    public byte[] encode() {
        return ByteBuffer.allocate(ENCODED_BYTES).put(signedData()).put(signature).array();
    }

    public static FileShardHeader decode(byte[] encoded) throws IOException {
        if (encoded == null || encoded.length != ENCODED_BYTES)
            throw new IOException("Invalid shard header length");
        try {
            var buffer = ByteBuffer.wrap(encoded);
            if (buffer.getInt() != MAGIC)
                throw new IOException("Unknown shard header format");
            String transfer = getUuid(buffer), reservation = getUuid(buffer);
            String source = getId(buffer), destination = getId(buffer), relay = getId(buffer);
            var range = new Range(buffer.getLong(), buffer.getInt(), buffer.getInt());
            return new FileShardHeader(transfer, reservation, source, destination, relay, range,
                    buffer.getLong(), buffer.getLong(), read(buffer, HASH_BYTES), read(buffer, KEY_BYTES),
                    read(buffer, SIGNATURE_BYTES));
        } catch (IllegalArgumentException exception) {
            throw new IOException("Invalid shard header", exception);
        }
    }

    public static final class Digest {

        private final Range range;
        private final MessageDigest digest;
        private int next;
        private boolean finished;

        public Digest(Range range) throws GeneralSecurityException {
            this.range = Objects.requireNonNull(range);
            this.next = range.firstChunk();
            this.digest = MessageDigest.getInstance("SHA-256");
        }

        public void add(int index, byte[] ciphertext) {
            if (finished || index != next || index >= range.endExclusive()
                    || ciphertext == null || ciphertext.length != range.ciphertextBytes(index)) {
                throw new IllegalArgumentException("Invalid shard chunk sequence");
            }
            digest.update(ciphertext);
            next++;
        }

        public byte[] finish() {
            if (finished || next != range.endExclusive())
                throw new IllegalStateException("Incomplete shard digest");
            finished = true;
            return digest.digest();
        }

        public boolean verifies(FileShardHeader header) {
            if (!range.equals(header.range()))
                throw new IllegalArgumentException("Shard digest range mismatch");
            return MessageDigest.isEqual(finish(), header.ciphertextHash);
        }
    }

    static byte[] sign(NodeIdentity identity, byte[] data) throws GeneralSecurityException {
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(identity.keyPair().getPrivate());
        signer.update(data);
        return signer.sign();
    }

    static void verifySignature(String id, byte[] keyBytes, byte[] data, byte[] signature)
            throws GeneralSecurityException {
        var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(keyBytes));
        if (!MessageDigest.isEqual(key.getEncoded(), keyBytes) || !id.equals(HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(keyBytes)))) {
            throw new GeneralSecurityException("Shard identity key mismatch");
        }
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(data);
        if (!verifier.verify(signature))
            throw new GeneralSecurityException("Invalid shard signature");
    }

    static byte[] copy(byte[] bytes, int length) {
        if (bytes == null || bytes.length != length)
            throw new IllegalArgumentException("Invalid shard field length");
        return bytes.clone();
    }

    private static void validateId(String id) {
        if (id == null || !NodeIdentity.isCanonicalId(id))
            throw new IllegalArgumentException("Invalid shard node ID");
    }

    private static void validateUuid(String id) {
        if (id == null || !CanonicalUuid.matchesParsed(id))
            throw new IllegalArgumentException("Invalid shard UUID");
    }

    private static void putUuid(ByteBuffer buffer, String id) {
        var uuid = UUID.fromString(id);
        buffer.putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits());
    }

    private static String getUuid(ByteBuffer buffer) {
        return new UUID(buffer.getLong(), buffer.getLong()).toString();
    }

    private static String getId(ByteBuffer buffer) {
        return HexFormat.of().formatHex(read(buffer, 32));
    }

    static byte[] read(ByteBuffer buffer, int length) {
        byte[] bytes = new byte[length];
        buffer.get(bytes);
        return bytes;
    }
}
