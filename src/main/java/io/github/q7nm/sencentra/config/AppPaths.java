package io.github.q7nm.sencentra.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class AppPaths {

    private static final String APP_NAME = "sencentra";

    private static final boolean WINDOWS = System.getProperty("os.name")
            .toLowerCase()
            .contains("win");

    private static final boolean MACOS = System.getProperty("os.name")
            .toLowerCase()
            .contains("mac");

    private static final Path DATA_DIRECTORY = resolveDataDirectory();
    private static final Path CONFIG_DIRECTORY = resolveConfigDirectory();

    private AppPaths() {
    }

    private static Path resolveDataDirectory() {
        String home = System.getProperty("user.home");

        if (WINDOWS) {
            String localAppData = System.getenv("LOCALAPPDATA");

            if (localAppData != null && !localAppData.isBlank()) {
                return Path.of(localAppData, "Sencentra");
            }

            return Path.of(home, "AppData", "Local", "Sencentra");
        }

        if (MACOS) {
            return Path.of(home, "Library", "Application Support", "Sencentra");
        }

        String xdgDataHome = System.getenv("XDG_DATA_HOME");

        if (xdgDataHome != null && !xdgDataHome.isBlank()) {
            return Path.of(xdgDataHome, APP_NAME);
        }

        return Path.of(home, ".local", "share", APP_NAME);
    }

    private static Path resolveConfigDirectory() {
        String home = System.getProperty("user.home");

        if (WINDOWS) {
            String appData = System.getenv("APPDATA");

            if (appData != null && !appData.isBlank()) {
                return Path.of(appData, "Sencentra");
            }

            return Path.of(home, "AppData", "Roaming", "Sencentra");
        }

        if (MACOS) {
            return Path.of(home, "Library", "Preferences", "Sencentra");
        }

        String xdgConfigHome = System.getenv("XDG_CONFIG_HOME");

        if (xdgConfigHome != null && !xdgConfigHome.isBlank()) {
            return Path.of(xdgConfigHome, APP_NAME);
        }

        return Path.of(home, ".config", APP_NAME);
    }

    public static Path getDataDirectory() {
        return DATA_DIRECTORY;
    }

    public static Path getConfigDirectory() {
        return CONFIG_DIRECTORY;
    }

    public static Path getDatabasePath() {
        return DATA_DIRECTORY.resolve("sencentra.db");
    }

    public static Path getKeysDirectory() {
        return DATA_DIRECTORY.resolve("keys");
    }

    public static void initialize() throws IOException {
        Files.createDirectories(DATA_DIRECTORY);
        Files.createDirectories(CONFIG_DIRECTORY);
        Files.createDirectories(getKeysDirectory());
    }
}
