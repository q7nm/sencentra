package io.github.q7nm.sencentra.messaging.model;

public record Message(
        String messageId,
        String sourceId,
        String destinationId,
        byte[] encryptedPayload,
        byte[] localPayload,
        long createdAt,
        String status,
        boolean unread,
        boolean control,
        boolean fileOffer) {

    public Message(String messageId, String sourceId, String destinationId,
            byte[] encryptedPayload, byte[] localPayload, long createdAt, String status,
            boolean unread, boolean control) {
        this(messageId, sourceId, destinationId, encryptedPayload, localPayload, createdAt, status, unread, control,
                false);
    }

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
        if ("DELETED".equals(status)) {
            if (encryptedPayload == null || encryptedPayload.length != 0 || localPayload != null || unread) {
                throw new IllegalArgumentException("Invalid deleted message marker");
            }
        } else if (fileOffer && localPayload == null) {
            if (!control || encryptedPayload == null || encryptedPayload.length != 0
                    || !("RECEIVED".equals(status) || "DELIVERED".equals(status)
                            || "READ".equals(status) || "EXPIRED".equals(status)))
                throw new IllegalArgumentException("Invalid retired attachment");
        } else if ("EXPIRED".equals(status)) {
            if (unread || encryptedPayload == null || localPayload == null || localPayload.length == 0
                    || (!control && encryptedPayload.length != 0)) {
                throw new IllegalArgumentException("Invalid expired message");
            }
        } else if (encryptedPayload == null || (encryptedPayload.length == 0
                && (!("QUEUED".equals(status) || "DELIVERED".equals(status) || "READ".equals(status)
                        || ("RECEIVED".equals(status) && !control))
                        || localPayload == null || localPayload.length == 0))) {
            throw new IllegalArgumentException("Payload must not be empty");
        }
        if (status == null || status.isBlank()) {
            throw new IllegalArgumentException("Status must not be empty");
        }

        if (fileOffer && !control)
            throw new IllegalArgumentException("Invalid file offer marker");
        if (control && unread && !fileOffer)
            throw new IllegalArgumentException("Control message cannot be unread");
        encryptedPayload = encryptedPayload.clone();
        localPayload = localPayload == null ? null : localPayload.clone();
    }

    public boolean visible() {
        return !control || fileOffer;
    }

    public boolean deleted() {
        return "DELETED".equals(status);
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
