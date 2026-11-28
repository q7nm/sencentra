package io.github.q7nm.spark.files.model;

import io.github.q7nm.spark.files.crypto.FileManifest;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

public record FileAttachmentMetadata(FileManifest manifest, String caption, String replyToMessageId) {
    public static final int MAX_CAPTION_BYTES = 4096;
    public static final int MAX_ENCODED_BYTES = 5 + FileManifest.MAX_MANIFEST_BYTES + 16 + MAX_CAPTION_BYTES;

    public FileAttachmentMetadata {
        Objects.requireNonNull(manifest);
        caption = caption == null ? "" : caption;
        validateCaption(caption);
        if (replyToMessageId != null && (!UUID.fromString(replyToMessageId).toString().equals(replyToMessageId)
                || manifest.transferId().equals(replyToMessageId)))
            throw new IllegalArgumentException("Invalid attachment reply");
    }

    public static void validateCaption(String caption) {
        if (caption == null || caption.length() > MAX_CAPTION_BYTES)
            throw new IllegalArgumentException("Invalid attachment caption");
        byte[] bytes = caption.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_CAPTION_BYTES || !caption.equals(new String(bytes, StandardCharsets.UTF_8)))
            throw new IllegalArgumentException("Invalid attachment caption");
    }

    public byte[] encode() throws IOException {
        byte[] file = manifest.encode();
        byte[] text = caption.getBytes(StandardCharsets.UTF_8);
        var buffer = ByteBuffer.allocate(5 + file.length + text.length + (replyToMessageId == null ? 0 : 16))
                .putShort((short) file.length).putShort((short) text.length)
                .put((byte) (replyToMessageId == null ? 0 : 1)).put(file);
        if (replyToMessageId != null) {
            var id = UUID.fromString(replyToMessageId);
            buffer.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
        }
        return buffer.put(text).array();
    }

    public static FileAttachmentMetadata decode(byte[] data) throws IOException {
        if (data == null || data.length < 5 || data.length > MAX_ENCODED_BYTES)
            throw new IOException("Invalid attachment metadata length");
        var buffer = ByteBuffer.wrap(data);
        int manifestBytes = Short.toUnsignedInt(buffer.getShort());
        int captionBytes = Short.toUnsignedInt(buffer.getShort());
        int reply = Byte.toUnsignedInt(buffer.get());
        if (manifestBytes == 0 || manifestBytes > FileManifest.MAX_MANIFEST_BYTES
                || captionBytes > MAX_CAPTION_BYTES || reply > 1
                || buffer.remaining() != manifestBytes + captionBytes + reply * 16)
            throw new IOException("Invalid attachment metadata geometry");
        byte[] file = new byte[manifestBytes];
        buffer.get(file);
        String target = reply == 0 ? null : new UUID(buffer.getLong(), buffer.getLong()).toString();
        String caption = StandardCharsets.UTF_8.newDecoder().decode(buffer).toString();
        try { return new FileAttachmentMetadata(FileManifest.decode(file), caption, target); }
        catch (IllegalArgumentException exception) { throw new IOException("Invalid attachment metadata", exception); }
    }
}
