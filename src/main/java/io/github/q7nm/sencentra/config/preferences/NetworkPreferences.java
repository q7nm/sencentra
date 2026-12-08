package io.github.q7nm.sencentra.config.preferences;

import io.github.q7nm.sencentra.config.NetworkLimits;

import java.sql.SQLException;

import io.github.q7nm.sencentra.storage.SettingsStorage;

public record NetworkPreferences(int port, String bindHost, String advertisedHost) {

    private static final String KEY = "network_startup_v1";

    public NetworkPreferences {
        if (port < 1 || port > 65535)
            throw new IllegalArgumentException("Invalid TCP port");
        bindHost = normalize(bindHost);
        advertisedHost = normalize(advertisedHost);
    }

    private static String normalize(String value) {
        if (value == null || value.isBlank())
            return null;
        String host = value.strip();
        if (host.length() > 255 || host.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c)))
            throw new IllegalArgumentException("Invalid network address");
        return host;
    }

    public static NetworkPreferences defaults() {
        return new NetworkPreferences(NetworkLimits.DEFAULT_PORT, null, null);
    }

    public NetworkPreferences override(Integer port, String bind, String host) {
        return new NetworkPreferences(port == null ? this.port : port, bind == null ? bindHost : bind,
                host == null ? advertisedHost : host);
    }

    public static NetworkPreferences load(SettingsStorage settings) throws SQLException {
        var stored = settings.findSetting(KEY);
        if (stored.isEmpty())
            return defaults();
        try {
            String[] fields = stored.get().split("\\n", -1);
            if (fields.length != 3)
                throw new IllegalArgumentException("Invalid network preferences");
            return new NetworkPreferences(Integer.parseInt(fields[0]), fields[1], fields[2]);
        } catch (IllegalArgumentException e) {
            throw new SQLException("Invalid stored network preferences; use --network-defaults to recover", e);
        }
    }

    public void save(SettingsStorage settings) throws SQLException {
        settings.saveSetting(KEY, port + "\n" + (bindHost == null ? "" : bindHost) + "\n"
                + (advertisedHost == null ? "" : advertisedHost));
    }
}
