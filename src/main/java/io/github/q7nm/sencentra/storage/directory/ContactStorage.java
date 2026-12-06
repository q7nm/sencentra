package io.github.q7nm.sencentra.storage.directory;

import io.github.q7nm.sencentra.storage.DatabaseManager;

import io.github.q7nm.sencentra.peer.Contact;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class ContactStorage {

    private final DatabaseManager databaseManager;

    public ContactStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    public void add(String nodeId, String nickname) throws SQLException {
        add(nodeId, nickname, null, null);
    }

    public void add(String nodeId, String nickname, String host, Integer port) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var statement = connection.prepareStatement("""
                        INSERT INTO contacts (node_id, nickname, created_at, manual_host, manual_port)
                        VALUES (?, ?, ?, ?, ?) ON CONFLICT(node_id) DO NOTHING
                        """)) {
            statement.setString(1, nodeId);
            statement.setString(2, nickname);
            statement.setLong(3, System.currentTimeMillis());
            statement.setString(4, host);
            if (port == null)
                statement.setNull(5, Types.INTEGER);
            else
                statement.setInt(5, port);
            statement.executeUpdate();
        }
    }

    public Optional<Contact> find(String nodeId) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT * FROM contacts WHERE node_id = ?")) {
            statement.setString(1, nodeId);
            try (var result = statement.executeQuery()) {
                return result.next() ? Optional.of(map(result)) : Optional.empty();
            }
        }
    }

    public List<Contact> findAll() throws SQLException {
        List<Contact> contacts = new ArrayList<>();
        try (var connection = databaseManager.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT * FROM contacts ORDER BY created_at, node_id");
                var result = statement.executeQuery()) {
            while (result.next())
                contacts.add(map(result));
        }
        return List.copyOf(contacts);
    }

    public void rename(String nodeId, String nickname) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var statement = connection.prepareStatement(
                        "UPDATE contacts SET nickname = ? WHERE node_id = ?")) {
            statement.setString(1, nickname);
            statement.setString(2, nodeId);
            requireUpdated(statement.executeUpdate());
        }
    }

    public void setAddress(String nodeId, String host, Integer port) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var statement = connection.prepareStatement(
                        "UPDATE contacts SET manual_host = ?, manual_port = ? WHERE node_id = ?")) {
            statement.setString(1, host);
            if (port == null)
                statement.setNull(2, Types.INTEGER);
            else
                statement.setInt(2, port);
            statement.setString(3, nodeId);
            requireUpdated(statement.executeUpdate());
        }
    }

    public void remove(String nodeId) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var statement = connection.prepareStatement(
                        "DELETE FROM contacts WHERE node_id = ?")) {
            statement.setString(1, nodeId);
            statement.executeUpdate();
        }
    }

    private void requireUpdated(int count) {
        if (count == 0)
            throw new IllegalArgumentException("Contact not found");
    }

    private Contact map(ResultSet result) throws SQLException {
        int value = result.getInt("manual_port");
        Integer port = result.wasNull() ? null : value;
        return new Contact(result.getString("node_id"), result.getString("nickname"),
                result.getString("manual_host"), port, result.getLong("created_at"));
    }
}
