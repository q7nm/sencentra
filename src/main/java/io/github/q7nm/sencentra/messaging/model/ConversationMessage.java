package io.github.q7nm.sencentra.messaging.model;

public record ConversationMessage(
        String messageId,
        String peerId,
        String sourceId,
        String text,
        long createdAt,
        String status,
        boolean outgoing,
        boolean unread,
        String replyToMessageId,
        long revision,
        FileAttachment attachment, boolean forwarded) {

    public ConversationMessage(String messageId, String peerId, String sourceId, String text, long createdAt,
            String status, boolean outgoing, boolean unread, String replyToMessageId, long revision,
            FileAttachment attachment) {
        this(messageId, peerId, sourceId, text, createdAt, status, outgoing, unread, replyToMessageId, revision,
                attachment, false);
    }

    public ConversationMessage(String messageId, String peerId, String sourceId,
            String text, long createdAt, String status, boolean outgoing, boolean unread,
            String replyToMessageId, long revision) {
        this(messageId, peerId, sourceId, text, createdAt, status, outgoing, unread, replyToMessageId, revision, null);
    }

    public boolean edited() {
        return revision > 0;
    }

    public ConversationMessage(String messageId, String peerId, String sourceId,
            String text, long createdAt, String status, boolean outgoing, boolean unread,
            String replyToMessageId) {
        this(messageId, peerId, sourceId, text, createdAt, status, outgoing, unread, replyToMessageId, 0);
    }

    public ConversationMessage(String messageId, String peerId, String sourceId,
            String text, long createdAt, String status, boolean outgoing, boolean unread) {
        this(messageId, peerId, sourceId, text, createdAt, status, outgoing, unread, null);
    }
}
