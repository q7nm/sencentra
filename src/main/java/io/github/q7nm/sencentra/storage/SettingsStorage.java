package io.github.q7nm.sencentra.storage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

public class SettingsStorage {

    private final DatabaseManager databaseManager;

    public SettingsStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    public void saveSetting(String key, String value) throws SQLException {

        validateKey(key);

        if (value == null) {
            throw new IllegalArgumentException("Value must not be null");
        }

        String sql = """
                INSERT INTO settings (setting_key, setting_value)
                VALUES (?, ?)
                ON CONFLICT(setting_key) DO UPDATE SET
                    setting_value = excluded.setting_value
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, key);
            statement.setString(2, value);

            statement.executeUpdate();
        }
    }

    public Optional<String> findSetting(String key) throws SQLException {

        validateKey(key);

        String sql = """
                SELECT setting_value
                FROM settings
                WHERE setting_key = ?
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, key);

            try (ResultSet resultSet = statement.executeQuery()) {

                if (resultSet.next()) {
                    return Optional.of(resultSet.getString("setting_value"));
                }

                return Optional.empty();
            }
        }
    }

    public boolean containsSetting(String key) throws SQLException {

        validateKey(key);

        String sql = """
                SELECT 1
                FROM settings
                WHERE setting_key = ?
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, key);

            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    public Map<String, String> findAllSettings() throws SQLException {

        String sql = """
                SELECT setting_key, setting_value
                FROM settings
                ORDER BY setting_key
                """;

        Map<String, String> settings = new HashMap<>();

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet resultSet = statement.executeQuery()) {

            while (resultSet.next()) {
                settings.put(
                        resultSet.getString("setting_key"),
                        resultSet.getString("setting_value"));
            }
        }

        return settings;
    }

    public void deleteSetting(String key) throws SQLException {

        validateKey(key);

        String sql = """
                DELETE FROM settings
                WHERE setting_key = ?
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, key);

            statement.executeUpdate();
        }
    }

    private void validateKey(String key) {

        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Setting key must not be empty");
        }
    }
}
