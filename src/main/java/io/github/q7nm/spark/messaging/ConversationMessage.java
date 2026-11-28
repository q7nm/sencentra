package io.github.q7nm.spark.messaging;

public record ConversationMessage(
        String messageId,
        String peerId,
        String sourceId,
        String text,
        long createdAt,
        String status,
        boolean outgoing,
        boolean unread) {
}
