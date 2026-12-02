package io.github.q7nm.spark.files.model;

public record FileStorageUsage(long quotaBytes, long reservedBytes, long storedBytes, int transfers) {
}
