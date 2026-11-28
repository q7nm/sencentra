package io.github.q7nm.spark.messaging;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

public record MessageContent(String text, String replyToMessageId) {

    public static final int MAX_BYTES = 512 * 1024 - 29;
    private static final byte[] REPLY_HEADER = {(byte) 0xff, 'S', 'P', 1};
    private static final int REPLY_OVERHEAD = REPLY_HEADER.length + 16;

    public MessageContent {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Message must not be empty");
        }
        if (replyToMessageId != null
                && !UUID.fromString(replyToMessageId).toString().equals(replyToMessageId)) {
            throw new IllegalArgumentException("Invalid reply message ID");
        }
    }

    public byte[] encode() {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        try {
            int overhead = replyToMessageId == null ? 0 : REPLY_OVERHEAD;
            if (body.length > MAX_BYTES - overhead) {
                throw new IllegalArgumentException("Message is too large");
            }
            if (replyToMessageId == null) return body.clone();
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
        if (data[0] == REPLY_HEADER[0]) {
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
        if (messageId.equals(replyToMessageId)) {
            throw new IllegalArgumentException("Message cannot reply to itself");
        }
        return this;
    }
}
