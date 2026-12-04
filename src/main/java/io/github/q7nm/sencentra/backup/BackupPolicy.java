package io.github.q7nm.sencentra.backup;

import java.nio.file.Path;
import java.util.Objects;

public record BackupPolicy(boolean enabled, Path directory, int intervalHours,
                           int retention, BackupSelection selection, boolean recoveryEnabled) {
    public BackupPolicy {
        Objects.requireNonNull(selection);
        if (intervalHours != 6 && intervalHours != 12 && intervalHours != 24 && intervalHours != 168)
            throw new IllegalArgumentException("Invalid backup interval");
        if (retention < 1 || retention > 30)
            throw new IllegalArgumentException("Invalid backup retention");
        if (enabled && directory == null)
            throw new IllegalArgumentException("Automatic backups require a directory");
        if (directory != null) directory = directory.toAbsolutePath().normalize();
    }

    public static BackupPolicy defaults() {
        return new BackupPolicy(false, null, 24, 5, BackupSelection.defaults(), false);
    }
}
