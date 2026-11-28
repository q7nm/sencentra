package io.github.q7nm.spark.messaging.model;

public record ConversationSummary(
        String peerId,
        String label,
        ConversationMessage lastMessage,
        long unreadCount) {
}
