package io.github.q7nm.spark.backup;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.concurrent.CompletionStage;

public interface BackupApi {
    enum Error { NONE, CONFIG_INVALID, COPY_FAILED, ROTATION_FAILED, STATE_FAILED }
    record Status(boolean running, long lastSuccessMillis, Error error) {}

    record Usage(long files,long bytes,boolean available) {}

    BackupPolicy policy();

    Usage usage() throws GeneralSecurityException,IOException;

    Status status();

    boolean operationPending();

    CompletionStage<Void> configureAsync(BackupPolicy requested, byte[] recoveryKey);

    CompletionStage<Path> createManual(Path destination, BackupSelection selection, boolean useConfiguredRecovery, byte[] recoveryKey);
}
