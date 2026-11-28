package io.github.q7nm.spark.messaging.model;

public record FileAttachment(String transferId, String fileName, String mediaType, long size,
        String state, boolean delivered, boolean paused, String spoolState) {
    public boolean localCopyAvailable() { return "COMPLETE".equals(spoolState); }
}
