package io.github.q7nm.spark.messaging.model;

public record ConversationSummary(
        String peerId,
        String label,
        ConversationMessage lastMessage,
        long unreadCount, boolean pinned,boolean archived) {
    public ConversationSummary(String peerId,String label,ConversationMessage lastMessage,long unreadCount) {
        this(peerId,label,lastMessage,unreadCount,false,false);
    }
}
