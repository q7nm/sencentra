package io.github.q7nm.sencentra.protocol.payload.files;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

public final class FileControl implements AutoCloseable {

    public enum Type {

        OFFER, ACCEPT, REJECT, PAUSE, RESUME, CANCEL, COMPLETE
    }

    private static final int KEY_BYTES = 32;
    private static final byte OFFER = 5;
    private static final byte ACCEPT = 6;
    private static final byte REJECT = 7;
    private static final byte PAUSE = 8, RESUME = 9, CANCEL = 10, COMPLETE = 11;

    private final Type type;
    private final String transferId;
    private final FileAttachmentMetadata attachment;
    private byte[] key;
    private final long revision;

    private FileControl(Type type, String transferId, FileAttachmentMetadata attachment, byte[] key, long revision) {
        this.type = Objects.requireNonNull(type);
        if (transferId == null || !CanonicalUuid.matchesParsed(transferId)) {
            throw new IllegalArgumentException("Invalid file transfer ID");
        }
        this.transferId = transferId;
        this.attachment = attachment;
        if (isLifecycle(type) ? revision <= 0 : revision != 0)
            throw new IllegalArgumentException("Invalid file control revision");
        this.revision = revision;
        if (type == Type.OFFER) {
            if (attachment == null || !transferId.equals(attachment.manifest().transferId())
                    || key == null || key.length != KEY_BYTES) {
                throw new IllegalArgumentException("Invalid file offer");
            }
            this.key = key.clone();
        } else if (type == Type.COMPLETE) {
            if (attachment != null || key == null || key.length != KEY_BYTES)
                throw new IllegalArgumentException("Invalid file completion proof");
            this.key = key.clone();
        } else if (attachment != null || key != null) {
            throw new IllegalArgumentException("Invalid file decision");
        }
    }

    public static FileControl offer(FileManifest manifest, byte[] key) {
        return offer(new FileAttachmentMetadata(manifest, "", null), key);
    }

    public static FileControl offer(FileAttachmentMetadata attachment, byte[] key) {
        return new FileControl(Type.OFFER, attachment.manifest().transferId(), attachment, key, 0);
    }

    public static FileControl decision(String id, boolean accepted) {
        return new FileControl(accepted ? Type.ACCEPT : Type.REJECT, id, null, null, 0);
    }

    public static FileControl completion(String id, byte[] proof) {
        return new FileControl(Type.COMPLETE, id, null, proof, 0);
    }

    public byte[] copyProof() {
        if (type != Type.COMPLETE || key == null)
            throw new IllegalStateException("File proof unavailable");
        return key.clone();
    }

    public static boolean isLifecycle(Type type) {
        return type == Type.PAUSE || type == Type.RESUME || type == Type.CANCEL;
    }

    public static FileControl lifecycle(Type type, String id, long revision) {
        if (!isLifecycle(type))
            throw new IllegalArgumentException("Invalid lifecycle command");
        return new FileControl(type, id, null, null, revision);
    }

    public long revision() {
        return revision;
    }

    public Type type() {
        return type;
    }

    public String transferId() {
        return transferId;
    }

    public FileManifest manifest() {
        return attachment == null ? null : attachment.manifest();
    }

    public FileAttachmentMetadata attachment() {
        return attachment;
    }

    public byte[] copyKey() {
        if (type != Type.OFFER || key == null)
            throw new IllegalStateException("File key unavailable");
        return key.clone();
    }

    public void validateFor(String messageId, String sourceId, String destinationId) {
        if (type == Type.OFFER) {
            if (!transferId.equals(messageId) || !manifest().sourceId().equals(sourceId)
                    || !manifest().destinationId().equals(destinationId)) {
                throw new SecurityException("File offer context mismatch");
            }
        } else if (transferId.equals(messageId)) {
            throw new SecurityException("File decision cannot target itself");
        }
    }

    public static boolean matches(byte[] data) {
        return data != null && data.length >= 4 && data[0] == (byte) 0xff
                && data[1] == 'S' && data[2] == 'P'
                && (data[3] >= OFFER && data[3] <= COMPLETE);
    }

    public byte[] encode() throws IOException {
        byte tag = switch (type) {
            case OFFER -> OFFER;
            case ACCEPT -> ACCEPT;
            case REJECT -> REJECT;
            case PAUSE -> PAUSE;
            case RESUME -> RESUME;
            case CANCEL -> CANCEL;
            case COMPLETE -> COMPLETE;
        };
        if (type == Type.OFFER) {
            if (key == null)
                throw new IllegalStateException("File offer is closed");
            byte[] metadata = attachment.encode();
            return ByteBuffer.allocate(4 + KEY_BYTES + metadata.length)
                    .put((byte) 0xff).put((byte) 'S').put((byte) 'P').put(tag)
                    .put(key).put(metadata).array();
        }
        UUID id = UUID.fromString(transferId);
        if (type == Type.COMPLETE && key == null)
            throw new IllegalStateException("File completion is closed");
        ByteBuffer result = ByteBuffer.allocate(type == Type.COMPLETE ? 52 : isLifecycle(type) ? 28 : 20)
                .put((byte) 0xff).put((byte) 'S').put((byte) 'P')
                .put(tag).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
        if (isLifecycle(type))
            result.putLong(revision);
        if (type == Type.COMPLETE)
            result.put(key);
        return result.array();
    }

    public static FileControl decode(byte[] data) throws IOException {
        if (!matches(data))
            throw new IOException("Invalid file control header");
        ByteBuffer buffer = ByteBuffer.wrap(data);
        buffer.position(4);
        if (data[3] == OFFER) {
            if (buffer.remaining() <= KEY_BYTES
                    || buffer.remaining() > KEY_BYTES + FileAttachmentMetadata.MAX_ENCODED_BYTES) {
                throw new IOException("Invalid file offer length");
            }
            byte[] key = new byte[KEY_BYTES];
            buffer.get(key);
            try {
                byte[] metadata = new byte[buffer.remaining()];
                buffer.get(metadata);
                return offer(FileAttachmentMetadata.decode(metadata), key);
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        }
        if (data[3] == COMPLETE) {
            if (buffer.remaining() != 48)
                throw new IOException("Invalid file completion length");
            String id = new UUID(buffer.getLong(), buffer.getLong()).toString();
            byte[] proof = new byte[KEY_BYTES];
            buffer.get(proof);
            try {
                return completion(id, proof);
            } finally {
                Arrays.fill(proof, (byte) 0);
            }
        }
        if (data[3] >= PAUSE) {
            if (buffer.remaining() != 24)
                throw new IOException("Invalid file lifecycle length");
            String id = new UUID(buffer.getLong(), buffer.getLong()).toString();
            Type type = data[3] == PAUSE ? Type.PAUSE : data[3] == RESUME ? Type.RESUME : Type.CANCEL;
            return lifecycle(type, id, buffer.getLong());
        }
        if (buffer.remaining() != 16)
            throw new IOException("Invalid file decision length");
        return decision(new UUID(buffer.getLong(), buffer.getLong()).toString(), data[3] == ACCEPT);
    }

    @Override
    public void close() {
        if (key != null) {
            Arrays.fill(key, (byte) 0);
            key = null;
        }
    }
}
