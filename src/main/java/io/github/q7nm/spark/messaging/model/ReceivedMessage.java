package io.github.q7nm.spark.messaging.model;

public record ReceivedMessage(
        String messageId,
        String sourceId,
        String text,
        long receivedAt,
        String replyToMessageId) {

    public ReceivedMessage(String messageId, String sourceId, String text, long receivedAt) {
        this(messageId, sourceId, text, receivedAt, null);
    }
}
