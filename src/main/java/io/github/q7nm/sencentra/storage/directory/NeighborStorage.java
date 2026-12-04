package io.github.q7nm.sencentra.storage.directory;

import io.github.q7nm.sencentra.storage.DatabaseManager;

import io.github.q7nm.sencentra.peer.Neighbor;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

public final class NeighborStorage {

    private final DatabaseManager databaseManager;

    public NeighborStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    public List<Neighbor> findAll() throws SQLException {
        List<Neighbor> neighbors = new ArrayList<>();
        try (var connection = databaseManager.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT node_id, host, port FROM neighbors ORDER BY node_id");
                var result = statement.executeQuery()) {
            while (result.next()) {
                neighbors.add(new Neighbor(result.getString("node_id"),
                        result.getString("host"), result.getInt("port")));
            }
        }
        return List.copyOf(neighbors);
    }

    public void save(Neighbor neighbor) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var statement = connection.prepareStatement("""
                        INSERT INTO neighbors (node_id, host, port) VALUES (?, ?, ?)
                        ON CONFLICT(node_id) DO UPDATE SET host = excluded.host, port = excluded.port
                        """)) {
            statement.setString(1, neighbor.nodeId());
            statement.setString(2, neighbor.host());
            statement.setInt(3, neighbor.port());
            statement.executeUpdate();
        }
    }

    public void remove(String nodeId) throws SQLException {
        try (var connection = databaseManager.getConnection();
                var statement = connection.prepareStatement(
                        "DELETE FROM neighbors WHERE node_id = ?")) {
            statement.setString(1, nodeId);
            statement.executeUpdate();
        }
    }
}
