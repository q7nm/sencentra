package io.github.q7nm.sencentra.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

import org.jspecify.annotations.Nullable;

public final class AppPaths {

    private static final String APP_NAME = "sencentra";

    private static final boolean WINDOWS = System.getProperty("os.name").toLowerCase().contains("win");

    private static final boolean MACOS = System.getProperty("os.name").toLowerCase().contains("mac");

    private static final Path DATA_DIRECTORY = resolveDataDirectory();

    private AppPaths() {
    }

    private static Path resolveDataDirectory() {
        String home = System.getProperty("user.home");

        if (WINDOWS) {
            String localAppData = System.getenv("LOCALAPPDATA");

            if (localAppData != null && !localAppData.isBlank()) {
                return Path.of(localAppData, APP_NAME);
            }

            return Path.of(home, "AppData", "Local", APP_NAME);
        }

        if (MACOS) {
            return Path.of(home, "Library", "Application Support", APP_NAME);
        }

        return resolveXdgDataDirectory(home, System.getenv("XDG_DATA_HOME"));
    }

    static Path resolveXdgDataDirectory(String home, @Nullable String xdgDataHome) {
        if (xdgDataHome != null && !xdgDataHome.isBlank()) {
            try {
                Path base = Path.of(xdgDataHome);
                if (base.isAbsolute())
                    return base.resolve(APP_NAME);
            } catch (InvalidPathException _) {
            }
        }

        return Path.of(home, ".local", "share", APP_NAME);
    }

    public static Path getDataDirectory() {
        return DATA_DIRECTORY;
    }

    public static Path getDatabasePath() {
        return DATA_DIRECTORY.resolve("sencentra.db");
    }

    public static Path getKeysDirectory() {
        return DATA_DIRECTORY.resolve("keys");
    }

    public static void initialize() throws IOException {
        Files.createDirectories(DATA_DIRECTORY);
        Files.createDirectories(getKeysDirectory());
    }
}
