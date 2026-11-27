package io.github.q7nm.spark.messaging;

public record ReceivedMessage(
        String messageId,
        String sourceId,
        String text,
        long receivedAt) {
}
