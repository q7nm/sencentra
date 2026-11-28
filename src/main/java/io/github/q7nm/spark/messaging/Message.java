package io.github.q7nm.spark.messaging;

public record Message(
        String messageId,
        String sourceId,
        String destinationId,
        byte[] encryptedPayload,
        byte[] localPayload,
        long createdAt,
        String status,
        boolean unread,
        boolean control) {

    public Message(String messageId, String sourceId, String destinationId,
            byte[] encryptedPayload, byte[] localPayload, long createdAt, String status, boolean unread) {
        this(messageId, sourceId, destinationId, encryptedPayload, localPayload, createdAt, status,
                unread, false);
    }

    public Message(String messageId, String sourceId, String destinationId,
            byte[] encryptedPayload, byte[] localPayload, long createdAt, String status) {
        this(messageId, sourceId, destinationId, encryptedPayload, localPayload,
                createdAt, status, "RECEIVED".equals(status));
    }

    public Message {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("Message ID must not be empty");
        }
        if (sourceId == null || sourceId.isBlank()) {
            throw new IllegalArgumentException("Source ID must not be empty");
        }
        if (destinationId == null || destinationId.isBlank()) {
            throw new IllegalArgumentException("Destination ID must not be empty");
        }
        if (encryptedPayload == null || (encryptedPayload.length == 0
                && (!("QUEUED".equals(status) || "DELIVERED".equals(status) || "READ".equals(status))
                        || localPayload == null || localPayload.length == 0))) {
            throw new IllegalArgumentException("Payload must not be empty");
        }
        if (status == null || status.isBlank()) {
            throw new IllegalArgumentException("Status must not be empty");
        }

        if (control && unread) throw new IllegalArgumentException("Control message cannot be unread");
        encryptedPayload = encryptedPayload.clone();
        localPayload = localPayload == null ? null : localPayload.clone();
    }

    @Override
    public byte[] encryptedPayload() {
        return encryptedPayload.clone();
    }

    @Override
    public byte[] localPayload() {
        return localPayload == null ? null : localPayload.clone();
    }
}
