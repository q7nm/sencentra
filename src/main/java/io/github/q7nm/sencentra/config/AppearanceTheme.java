package io.github.q7nm.sencentra.config;

import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

import java.nio.file.Files;
import java.sql.SQLException;

public enum AppearanceTheme {
    SYSTEM, LIGHT, DARK;

    private static final String KEY = "appearance_theme";

    public static AppearanceTheme load(SettingsStorage settings) throws SQLException {
        return settings.findSetting(KEY).map(value -> switch (value) {
            case "LIGHT" -> LIGHT;
            case "DARK" -> DARK;
            default -> SYSTEM;
        }).orElse(SYSTEM);
    }

    // Appearance is not secret. Read an existing profile without initializing
    // or migrating its database, and never prevent unlock over a theme setting.
    public static AppearanceTheme forStartup() {
        if (!Files.isRegularFile(AppPaths.getDatabasePath()))
            return SYSTEM;
        try {
            return load(new SettingsStorage(new DatabaseManager()));
        } catch (SQLException | RuntimeException error) {
            return SYSTEM;
        }
    }

    public void save(SettingsStorage settings) throws SQLException {
        settings.saveSetting(KEY, name());
    }
}
