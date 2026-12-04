package io.github.q7nm.sencentra.protocol.payload.storage;

public record StorageCapacityPayload(long availableBytes, long availableFileBytes,
        int availableSlots, long maxRetentionMillis, byte[] signature) {

    public StorageCapacityPayload {
        if (availableBytes < 0 || availableFileBytes < 0 || availableFileBytes > availableBytes
                || availableSlots < 0 || availableSlots > 1024
                || maxRetentionMillis < 0 || maxRetentionMillis > 604800000L
                || signature == null || signature.length != 64) {
            throw new IllegalArgumentException("Invalid storage capacity");
        }
        signature = signature.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }
}
