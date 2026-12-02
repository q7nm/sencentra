package io.github.q7nm.spark.backup;

import io.github.q7nm.spark.backup.BackupService.Status;
import io.github.q7nm.spark.backup.BackupService.Usage;
import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.concurrent.CompletionStage;

public interface BackupApi {
    BackupPolicy policy();

    Usage usage() throws GeneralSecurityException,IOException;

    Status status();

    boolean operationPending();

    CompletionStage<Void> configureAsync(BackupPolicy requested, byte[] recoveryKey);

    CompletionStage<Path> createManual(Path destination, BackupSelection selection, boolean useConfiguredRecovery, byte[] recoveryKey);
}
