package io.github.q7nm.sencentra.files.storage;

import io.github.q7nm.sencentra.files.crypto.FileManifest;

import io.github.q7nm.sencentra.storage.SettingsStorage;

import java.sql.SQLException;
import java.util.Objects;

public record FileStoragePolicy(long autoAcceptBytes, long quotaBytes, long retentionMillis) {

    public static final long MIB = 1024L * 1024;
    public static final long DEFAULT_QUOTA = 2048 * MIB;
    public static final long DISK_RESERVE = 256 * MIB;
    public static final long MAX_QUOTA = 1024L * 1024 * MIB;
    private static final String SETTING = "file_storage_policy";

    public FileStoragePolicy {
        if (autoAcceptBytes < 0 || autoAcceptBytes > FileManifest.MAX_FILE_BYTES
                || quotaBytes < 0 || quotaBytes > MAX_QUOTA
                || retentionMillis < 0 || retentionMillis > 365L * 24 * 60 * 60 * 1000) {
            throw new IllegalArgumentException("Invalid file storage policy");
        }
    }

    public static FileStoragePolicy defaults() {
        return new FileStoragePolicy(25 * MIB, DEFAULT_QUOTA, 0);
    }

    public boolean shouldAutoAccept(FileManifest manifest, boolean savedContact) {
        Objects.requireNonNull(manifest);
        return savedContact && autoAcceptBytes > 0 && manifest.size() <= autoAcceptBytes;
    }

    public static FileStoragePolicy load(SettingsStorage settings) throws SQLException {
        var value = settings.findSetting(SETTING);
        if (value.isEmpty())
            return defaults();
        String[] parts = value.get().split(":", -1);
        if (parts.length != 3)
            throw new SQLException("Invalid file storage policy");
        try {
            return new FileStoragePolicy(Long.parseLong(parts[0]), Long.parseLong(parts[1]),
                    Long.parseLong(parts[2]));
        } catch (IllegalArgumentException exception) {
            throw new SQLException("Invalid file storage policy", exception);
        }
    }

    public void save(SettingsStorage settings) throws SQLException {
        settings.saveSetting(SETTING, autoAcceptBytes + ":" + quotaBytes + ":" + retentionMillis);
    }
}
