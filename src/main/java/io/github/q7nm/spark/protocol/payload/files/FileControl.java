package io.github.q7nm.spark.protocol.payload.files;

import io.github.q7nm.spark.files.crypto.FileManifest;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

public final class FileControl implements AutoCloseable {

    public enum Type { OFFER, ACCEPT, REJECT }

    private static final int KEY_BYTES = 32;
    private static final byte OFFER = 5;
    private static final byte ACCEPT = 6;
    private static final byte REJECT = 7;

    private final Type type;
    private final String transferId;
    private final FileManifest manifest;
    private byte[] key;

    private FileControl(Type type, String transferId, FileManifest manifest, byte[] key) {
        this.type = Objects.requireNonNull(type);
        if (transferId == null || !UUID.fromString(transferId).toString().equals(transferId)) {
            throw new IllegalArgumentException("Invalid file transfer ID");
        }
        this.transferId = transferId;
        this.manifest = manifest;
        if (type == Type.OFFER) {
            if (manifest == null || !transferId.equals(manifest.transferId())
                    || key == null || key.length != KEY_BYTES) {
                throw new IllegalArgumentException("Invalid file offer");
            }
            this.key = key.clone();
        } else if (manifest != null || key != null) {
            throw new IllegalArgumentException("Invalid file decision");
        }
    }

    public static FileControl offer(FileManifest manifest, byte[] key) {
        return new FileControl(Type.OFFER, manifest.transferId(), manifest, key);
    }

    public static FileControl decision(String id, boolean accepted) {
        return new FileControl(accepted ? Type.ACCEPT : Type.REJECT, id, null, null);
    }

    public Type type() { return type; }
    public String transferId() { return transferId; }
    public FileManifest manifest() { return manifest; }
    public byte[] copyKey() {
        if (key == null) throw new IllegalStateException("File key unavailable");
        return key.clone();
    }

    public void validateFor(String messageId, String sourceId, String destinationId) {
        if (type == Type.OFFER) {
            if (!transferId.equals(messageId) || !manifest.sourceId().equals(sourceId)
                    || !manifest.destinationId().equals(destinationId)) {
                throw new SecurityException("File offer context mismatch");
            }
        } else if (transferId.equals(messageId)) {
            throw new SecurityException("File decision cannot target itself");
        }
    }

    public static boolean matches(byte[] data) {
        return data != null && data.length >= 4 && data[0] == (byte) 0xff
                && data[1] == 'S' && data[2] == 'P'
                && (data[3] == OFFER || data[3] == ACCEPT || data[3] == REJECT);
    }

    public byte[] encode() throws IOException {
        byte tag = type == Type.OFFER ? OFFER : type == Type.ACCEPT ? ACCEPT : REJECT;
        if (type == Type.OFFER) {
            if (key == null) throw new IllegalStateException("File offer is closed");
            byte[] metadata = manifest.encode();
            return ByteBuffer.allocate(4 + KEY_BYTES + metadata.length)
                    .put((byte) 0xff).put((byte) 'S').put((byte) 'P').put(tag)
                    .put(key).put(metadata).array();
        }
        UUID id = UUID.fromString(transferId);
        return ByteBuffer.allocate(20).put((byte) 0xff).put((byte) 'S').put((byte) 'P')
                .put(tag).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }

    public static FileControl decode(byte[] data) throws IOException {
        if (!matches(data)) throw new IOException("Invalid file control header");
        ByteBuffer buffer = ByteBuffer.wrap(data);
        buffer.position(4);
        if (data[3] == OFFER) {
            if (buffer.remaining() <= KEY_BYTES
                    || buffer.remaining() > KEY_BYTES + FileManifest.MAX_MANIFEST_BYTES) {
                throw new IOException("Invalid file offer length");
            }
            byte[] key = new byte[KEY_BYTES];
            buffer.get(key);
            try {
                byte[] metadata = new byte[buffer.remaining()];
                buffer.get(metadata);
                return offer(FileManifest.decode(metadata), key);
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        }
        if (buffer.remaining() != 16) throw new IOException("Invalid file decision length");
        return decision(new UUID(buffer.getLong(), buffer.getLong()).toString(), data[3] == ACCEPT);
    }

    @Override public void close() {
        if (key != null) {
            Arrays.fill(key, (byte) 0);
            key = null;
        }
    }
}
