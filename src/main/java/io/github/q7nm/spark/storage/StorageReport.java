package io.github.q7nm.spark.storage;

import io.github.q7nm.spark.backup.BackupApi;

public record StorageReport(long databaseBytes,long sidecarBytes,long profileOtherBytes,long freeDiskBytes,
        long reusableDatabaseBytes,long historyPayloadBytes,long localStoredBytes,long localReservedBytes,
        long relayMessageBytes,long relayFileBytes,long relayReservedBytes,long localQuotaBytes,
        long localTransfers,long relayReservations,BackupApi.Usage automaticBackups) {}
