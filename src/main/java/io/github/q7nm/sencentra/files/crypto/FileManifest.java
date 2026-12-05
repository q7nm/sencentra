package io.github.q7nm.sencentra.files.crypto;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

public record FileManifest(String transferId, String sourceId, String destinationId,
        long createdAt, String fileName, String mediaType, long size, String sha256) {

    public static final long MAX_FILE_BYTES = 1024L * 1024 * 1024;
    public static final int CHUNK_BYTES = 240 * 1024;
    public static final int CHUNK_OVERHEAD = 29;
    public static final int MAX_MANIFEST_BYTES = 1024;
    private static final int MAGIC = 0x534E4631;
    private static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    public FileManifest {
        if (transferId == null || !CanonicalUuid.matchesParsed(transferId)) {
            throw new IllegalArgumentException("Invalid file transfer ID");
        }
        validateNodeId(sourceId);
        validateNodeId(destinationId);
        if (sourceId.equals(destinationId) || createdAt <= 0 || size < 0 || size > MAX_FILE_BYTES
                || sha256 == null || !sha256.matches("[0-9a-f]{64}")
                || (size == 0 && !EMPTY_SHA256.equals(sha256))) {
            throw new IllegalArgumentException("Invalid file metadata");
        }
        validateFileName(fileName);
        if (mediaType == null || !mediaType.matches("[A-Za-z0-9!#$&^_.+\\-]{1,63}/[A-Za-z0-9!#$&^_.+\\-]{1,63}")) {
            throw new IllegalArgumentException("Invalid file media type");
        }
    }

    private static void validateNodeId(String id) {
        if (id == null || !NodeIdentity.isCanonicalId(id)) {
            throw new IllegalArgumentException("Invalid file participant");
        }
    }

    private static void validateFileName(String name) {
        if (name == null || name.isBlank() || ".".equals(name) || "..".equals(name)
                || name.endsWith(".") || name.endsWith(" ")
                || !StandardCharsets.UTF_8.newEncoder().canEncode(name)
                || name.getBytes(StandardCharsets.UTF_8).length > 255
                || name.codePoints().anyMatch(c -> Character.isISOControl(c)
                        || Character.getType(c) == Character.FORMAT
                        || "/\\:<>\"|?*".indexOf(c) >= 0)) {
            throw new IllegalArgumentException("Invalid portable file name");
        }
        String base = name.split("\\.", 2)[0].stripTrailing().toUpperCase(Locale.ROOT);
        if (base.matches("CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]")) {
            throw new IllegalArgumentException("Reserved file name");
        }
    }

    public int chunkCount() {
        return Math.toIntExact((size + CHUNK_BYTES - 1) / CHUNK_BYTES);
    }

    public int plaintextBytes(int index) {
        if (index < 0 || index >= chunkCount()) {
            throw new IllegalArgumentException("Invalid file chunk index");
        }
        return (int) Math.min(CHUNK_BYTES, size - (long) index * CHUNK_BYTES);
    }

    public int ciphertextBytes(int index) {
        return plaintextBytes(index) + CHUNK_OVERHEAD;
    }

    public long ciphertextBytes() {
        return size + (long) chunkCount() * CHUNK_OVERHEAD;
    }

    public byte[] encode() throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            UUID id = UUID.fromString(transferId);
            out.writeInt(MAGIC);
            out.writeLong(id.getMostSignificantBits());
            out.writeLong(id.getLeastSignificantBits());
            out.write(HexFormat.of().parseHex(sourceId));
            out.write(HexFormat.of().parseHex(destinationId));
            out.writeLong(createdAt);
            out.writeLong(size);
            out.write(HexFormat.of().parseHex(sha256));
            writeText(out, fileName);
            writeText(out, mediaType);
        }
        return buffer.toByteArray();
    }

    public byte[] digest() throws IOException, GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(encode());
    }

    public static FileManifest decode(byte[] encoded) throws IOException {
        if (encoded == null || encoded.length == 0 || encoded.length > MAX_MANIFEST_BYTES) {
            throw new IOException("Invalid file manifest length");
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(encoded))) {
            if (in.readInt() != MAGIC)
                throw new IOException("Unknown file manifest format");
            String id = new UUID(in.readLong(), in.readLong()).toString();
            String source = HexFormat.of().formatHex(readBytes(in, 32));
            String destination = HexFormat.of().formatHex(readBytes(in, 32));
            long createdAt = in.readLong();
            long size = in.readLong();
            String sha256 = HexFormat.of().formatHex(readBytes(in, 32));
            String name = readText(in, 255);
            String mediaType = readText(in, 127);
            if (in.read() != -1)
                throw new IOException("Trailing file manifest data");
            return new FileManifest(id, source, destination, createdAt, name, mediaType, size, sha256);
        } catch (IllegalArgumentException exception) {
            throw new IOException("Invalid file manifest", exception);
        }
    }

    private static void writeText(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    private static String readText(DataInputStream in, int maxBytes) throws IOException {
        int length = in.readUnsignedShort();
        if (length == 0 || length > maxBytes)
            throw new IOException("Invalid file manifest text length");
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(readBytes(in, length))).toString();
    }

    private static byte[] readBytes(DataInputStream in, int length) throws IOException {
        byte[] bytes = in.readNBytes(length);
        if (bytes.length != length)
            throw new EOFException("Truncated file manifest");
        return bytes;
    }
}
