package io.github.q7nm.spark.storage;

import io.github.q7nm.spark.model.PeerAddress;
import io.github.q7nm.spark.model.PeerInfo;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public class PeerStorage {

    private final DatabaseManager databaseManager;

    public PeerStorage(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    public void savePeer(PeerInfo peer) throws SQLException {

        String sql = """
                INSERT INTO peers (
                    node_id,
                    public_key,
                    display_name,
                    first_seen,
                    last_seen
                )
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(node_id) DO UPDATE SET
                    public_key = excluded.public_key,
                    display_name = COALESCE(excluded.display_name, peers.display_name),
                    last_seen = excluded.last_seen
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, peer.nodeId());
            statement.setBytes(2, peer.publicKey());
            statement.setString(3, peer.displayName());
            statement.setLong(4, peer.firstSeen());
            statement.setLong(5, peer.lastSeen());

            statement.executeUpdate();
        }
    }

    public Optional<PeerInfo> findPeerById(String nodeId)
            throws SQLException {

        String sql = """
                SELECT node_id, public_key, display_name, first_seen, last_seen
                FROM peers
                WHERE node_id = ?
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, nodeId);

            try (ResultSet resultSet = statement.executeQuery()) {

                if (resultSet.next()) {
                    return Optional.of(mapPeer(resultSet));
                }

                return Optional.empty();
            }
        }
    }

    public List<PeerInfo> findAllPeers() throws SQLException {

        String sql = """
                SELECT node_id, public_key, display_name, first_seen, last_seen
                FROM peers
                ORDER BY last_seen DESC
                """;

        List<PeerInfo> peers = new ArrayList<>();

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet resultSet = statement.executeQuery()) {

            while (resultSet.next()) {
                peers.add(mapPeer(resultSet));
            }
        }

        return peers;
    }

    public void saveAddress(PeerAddress address) throws SQLException {

        String sql = """
                INSERT INTO peer_addresses (
                    node_id,
                    host,
                    port,
                    last_successful
                )
                VALUES (?, ?, ?, ?)
                ON CONFLICT(node_id, host, port) DO UPDATE SET
                    last_successful = COALESCE(
                        excluded.last_successful,
                        peer_addresses.last_successful)
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, address.nodeId());
            statement.setString(2, address.host());
            statement.setInt(3, address.port());

            if (address.lastSuccessful() == null) {
                statement.setNull(4, java.sql.Types.BIGINT);
            } else {
                statement.setLong(4, address.lastSuccessful());
            }

            statement.executeUpdate();
        }
    }

    public List<PeerAddress> findAddresses(String nodeId)
            throws SQLException {

        String sql = """
                SELECT node_id, host, port, last_successful
                FROM peer_addresses
                WHERE node_id = ?
                ORDER BY last_successful DESC
                """;

        List<PeerAddress> addresses = new ArrayList<>();

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, nodeId);

            try (ResultSet resultSet = statement.executeQuery()) {

                while (resultSet.next()) {

                    long lastSuccessful = resultSet.getLong("last_successful");

                    Long timestamp = resultSet.wasNull()
                            ? null
                            : lastSuccessful;

                    addresses.add(new PeerAddress(
                            resultSet.getString("node_id"),
                            resultSet.getString("host"),
                            resultSet.getInt("port"),
                            timestamp));
                }
            }
        }

        return addresses;
    }

    public void updateLastSeen(String nodeId, long timestamp)
            throws SQLException {

        String sql = """
                UPDATE peers
                SET last_seen = ?
                WHERE node_id = ?
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setLong(1, timestamp);
            statement.setString(2, nodeId);

            statement.executeUpdate();
        }
    }

    public void updateAddressLastSuccessful(
            String nodeId,
            String host,
            int port,
            long timestamp) throws SQLException {

        String sql = """
                UPDATE peer_addresses
                SET last_successful = ?
                WHERE node_id = ? AND host = ? AND port = ?
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setLong(1, timestamp);
            statement.setString(2, nodeId);
            statement.setString(3, host);
            statement.setInt(4, port);

            statement.executeUpdate();
        }
    }

    public void removePeer(String nodeId) throws SQLException {

        String sql = """
                DELETE FROM peers
                WHERE node_id = ?
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, nodeId);

            statement.executeUpdate();
        }
    }

    private PeerInfo mapPeer(ResultSet resultSet) throws SQLException {

        return new PeerInfo(
                resultSet.getString("node_id"),
                resultSet.getBytes("public_key"),
                resultSet.getString("display_name"),
                resultSet.getLong("first_seen"),
                resultSet.getLong("last_seen"));
    }
}
