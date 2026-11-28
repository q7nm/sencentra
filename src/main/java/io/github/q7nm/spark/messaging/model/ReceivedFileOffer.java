package io.github.q7nm.spark.messaging.model;

public record ReceivedFileOffer(String transferId, String sourceId, String fileName, String caption) {}
