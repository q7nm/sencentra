package io.github.q7nm.sencentra.messaging.model;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

public record MessageContent(String text, String replyToMessageId, String readMessageId,
        String editMessageId, long revision, String deleteMessageId, boolean forwarded) {

    public static final int MAX_BYTES = 512 * 1024 - 29;
    private static final int HEADER_BYTES = 4;
    private static final int TARGET_BYTES = HEADER_BYTES + 16;
    private static final int EDIT_BYTES = TARGET_BYTES + Long.BYTES;
    private static final byte TEXT = 0;
    private static final byte REPLY = 1;
    private static final byte READ = 2;
    private static final byte EDIT = 3;
    private static final byte DELETE = 4;
    private static final byte LEGACY_FORWARDED = 5;
    private static final byte FORWARDED = 12;

    public static void normalizeStoredForward(byte[] data) {
        if (data != null && data.length > HEADER_BYTES && data[0] == (byte) 0xff && data[1] == 'S' && data[2] == 'P'
                && data[3] == LEGACY_FORWARDED)
            data[3] = FORWARDED;
    }

    public MessageContent(String text, String replyToMessageId, String readMessageId, String editMessageId,
            long revision, String deleteMessageId) {
        this(text, replyToMessageId, readMessageId, editMessageId, revision, deleteMessageId, false);
    }

    public static MessageContent forwarded(String text) {
        return new MessageContent(text, null, null, null, 0, null, true);
    }

    public MessageContent(String text, String replyToMessageId) {
        this(text, replyToMessageId, null, null, 0, null);
    }

    public static MessageContent readReceipt(String messageId) {
        return new MessageContent(null, null, messageId, null, 0, null);
    }

    public static MessageContent edit(String messageId, long revision, String text) {
        return new MessageContent(text, null, null, messageId, revision, null);
    }

    public static MessageContent delete(String messageId) {
        return new MessageContent(null, null, null, null, 0, messageId);
    }

    public boolean isDelete() {
        return deleteMessageId != null;
    }

    public boolean isReadReceipt() {
        return readMessageId != null;
    }

    public boolean isEdit() {
        return editMessageId != null;
    }

    public boolean isControl() {
        return isReadReceipt() || isEdit() || isDelete();
    }

    public MessageContent {
        if (forwarded && (replyToMessageId != null || readMessageId != null || editMessageId != null
                || deleteMessageId != null || revision != 0))
            throw new IllegalArgumentException("Invalid forwarded content");
        if (deleteMessageId != null) {
            validateUuid(deleteMessageId);
            if (text != null || replyToMessageId != null || readMessageId != null
                    || editMessageId != null || revision != 0) {
                throw new IllegalArgumentException("Invalid deletion");
            }
        } else if (readMessageId != null) {
            validateUuid(readMessageId);
            if (text != null || replyToMessageId != null || editMessageId != null || revision != 0) {
                throw new IllegalArgumentException("Invalid read receipt");
            }
        } else {
            if (text == null || text.isBlank())
                throw new IllegalArgumentException("Message must not be empty");
            if (text.length() > MAX_BYTES - HEADER_BYTES || !StandardCharsets.UTF_8.newEncoder().canEncode(text))
                throw new IllegalArgumentException("Invalid message text");
            if (editMessageId != null) {
                validateUuid(editMessageId);
                if (revision <= 0 || replyToMessageId != null) {
                    throw new IllegalArgumentException("Invalid edit");
                }
            } else if (revision != 0) {
                throw new IllegalArgumentException("Unexpected revision");
            }
            if (replyToMessageId != null)
                validateUuid(replyToMessageId);
        }
    }

    public byte[] encode() {
        byte type = isDelete() ? DELETE
                : isReadReceipt() ? READ
                        : isEdit() ? EDIT
                                : forwarded ? FORWARDED : replyToMessageId != null ? REPLY : TEXT;
        int overhead = type == EDIT ? EDIT_BYTES : (type == TEXT || type == FORWARDED) ? HEADER_BYTES : TARGET_BYTES;
        byte[] body = text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
        try {
            if (body.length > MAX_BYTES - overhead)
                throw new IllegalArgumentException("Message is too large");
            ByteBuffer buffer = ByteBuffer.allocate(overhead + body.length);
            buffer.put((byte) 0xff).put((byte) 'S').put((byte) 'P').put(type);
            if (type != TEXT && type != FORWARDED) {
                UUID target = UUID.fromString(type == DELETE ? deleteMessageId
                        : type == READ ? readMessageId : type == EDIT ? editMessageId : replyToMessageId);
                buffer.putLong(target.getMostSignificantBits()).putLong(target.getLeastSignificantBits());
            }
            if (type == EDIT)
                buffer.putLong(revision);
            return buffer.put(body).array();
        } finally {
            Arrays.fill(body, (byte) 0);
        }
    }

    public static MessageContent decode(byte[] data) throws CharacterCodingException {
        if (data == null || data.length <= HEADER_BYTES || data.length > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid message content length");
        }
        ByteBuffer buffer = ByteBuffer.wrap(data);
        if (buffer.get() != (byte) 0xff || buffer.get() != 'S' || buffer.get() != 'P') {
            throw new IllegalArgumentException("Invalid message header");
        }
        byte type = buffer.get();
        if (type == TEXT)
            return new MessageContent(decodeText(buffer), null);
        if (type == FORWARDED || type == LEGACY_FORWARDED)
            return forwarded(decodeText(buffer));
        if (type != READ && type != REPLY && type != EDIT && type != DELETE) {
            throw new IllegalArgumentException("Unknown message content type");
        }
        if (buffer.remaining() < 16)
            throw new IllegalArgumentException("Truncated message target");
        String target = new UUID(buffer.getLong(), buffer.getLong()).toString();
        if (type == READ || type == DELETE) {
            if (buffer.hasRemaining())
                throw new IllegalArgumentException("Invalid control length");
            return type == READ ? readReceipt(target) : delete(target);
        }
        if (type == EDIT) {
            if (buffer.remaining() <= Long.BYTES)
                throw new IllegalArgumentException("Truncated edit");
            long revision = buffer.getLong();
            return edit(target, revision, decodeText(buffer));
        }
        return new MessageContent(decodeText(buffer), target);
    }

    private static String decodeText(ByteBuffer buffer) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().decode(buffer).toString();
    }

    private static void validateUuid(String value) {
        if (value == null || !CanonicalUuid.matchesParsed(value)) {
            throw new IllegalArgumentException("Invalid message UUID");
        }
    }

    public MessageContent validateFor(String messageId) {
        if (messageId.equals(replyToMessageId) || messageId.equals(readMessageId)
                || messageId.equals(editMessageId) || messageId.equals(deleteMessageId)) {
            throw new IllegalArgumentException("Message cannot target itself");
        }
        return this;
    }
}
