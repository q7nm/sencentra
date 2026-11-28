package io.github.q7nm.spark.messaging;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

public record MessageContent(String text, String replyToMessageId, String readMessageId) {

    public MessageContent(String text, String replyToMessageId) {
        this(text, replyToMessageId, null);
    }

    public static MessageContent readReceipt(String messageId) {
        return new MessageContent(null, null, messageId);
    }

    public boolean isReadReceipt() {
        return readMessageId != null;
    }

    public static final int MAX_BYTES = 512 * 1024 - 29;
    private static final byte[] TEXT_HEADER = {(byte) 0xff, 'S', 'P', 0};
    private static final byte[] REPLY_HEADER = {(byte) 0xff, 'S', 'P', 1};
    private static final byte[] READ_HEADER = {(byte) 0xff, 'S', 'P', 2};
    private static final int REPLY_OVERHEAD = REPLY_HEADER.length + 16;

    public MessageContent {
        if (readMessageId != null) {
            if (text != null || replyToMessageId != null
                    || !UUID.fromString(readMessageId).toString().equals(readMessageId)) {
                throw new IllegalArgumentException("Invalid read receipt content");
            }
        } else if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Message must not be empty");
        }
        if (replyToMessageId != null
                && !UUID.fromString(replyToMessageId).toString().equals(replyToMessageId)) {
            throw new IllegalArgumentException("Invalid reply message ID");
        }
    }

    public byte[] encode() {
        if (isReadReceipt()) {
            UUID target = UUID.fromString(readMessageId);
            return ByteBuffer.allocate(REPLY_OVERHEAD).put(READ_HEADER)
                    .putLong(target.getMostSignificantBits()).putLong(target.getLeastSignificantBits()).array();
        }
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        try {
            int overhead = replyToMessageId == null ? TEXT_HEADER.length : REPLY_OVERHEAD;
            if (body.length > MAX_BYTES - overhead) {
                throw new IllegalArgumentException("Message is too large");
            }
            if (replyToMessageId == null) {
                return ByteBuffer.allocate(overhead + body.length).put(TEXT_HEADER).put(body).array();
            }
            UUID target = UUID.fromString(replyToMessageId);
            return ByteBuffer.allocate(overhead + body.length).put(REPLY_HEADER)
                    .putLong(target.getMostSignificantBits()).putLong(target.getLeastSignificantBits())
                    .put(body).array();
        } finally {
            Arrays.fill(body, (byte) 0);
        }
    }

    public static MessageContent decode(byte[] data) throws CharacterCodingException {
        if (data == null || data.length == 0 || data.length > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid message content length");
        }
        ByteBuffer buffer = ByteBuffer.wrap(data);
        String replyTo = null;
        if (data.length <= TEXT_HEADER.length || data[0] != TEXT_HEADER[0]) {
            throw new IllegalArgumentException("Invalid message header");
        }
        if (Arrays.equals(data, 0, TEXT_HEADER.length, TEXT_HEADER, 0, TEXT_HEADER.length)) {
            buffer.position(TEXT_HEADER.length);
        } else {
            if (data.length == REPLY_OVERHEAD && Arrays.equals(data, 0, READ_HEADER.length,
                    READ_HEADER, 0, READ_HEADER.length)) {
                buffer.position(READ_HEADER.length);
                return readReceipt(new UUID(buffer.getLong(), buffer.getLong()).toString());
            }
            if (data.length <= REPLY_OVERHEAD
                    || !Arrays.equals(data, 0, REPLY_HEADER.length,
                            REPLY_HEADER, 0, REPLY_HEADER.length)) {
                throw new IllegalArgumentException("Unsupported or truncated message content");
            }
            buffer.position(REPLY_HEADER.length);
            replyTo = new UUID(buffer.getLong(), buffer.getLong()).toString();
        }
        String text = StandardCharsets.UTF_8.newDecoder().decode(buffer).toString();
        return new MessageContent(text, replyTo);
    }

    public MessageContent validateFor(String messageId) {
        if (messageId.equals(replyToMessageId) || messageId.equals(readMessageId)) {
            throw new IllegalArgumentException("Message cannot reply to itself");
        }
        return this;
    }
}
