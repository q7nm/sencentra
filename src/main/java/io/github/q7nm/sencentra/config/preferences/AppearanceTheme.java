package io.github.q7nm.sencentra.config.preferences;

import io.github.q7nm.sencentra.config.AppPaths;

import java.nio.file.Files;
import java.sql.SQLException;

import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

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
