package io.github.q7nm.spark.storage.directory;

import io.github.q7nm.spark.storage.DatabaseManager;

import io.github.q7nm.spark.peer.PeerAddress;
import io.github.q7nm.spark.peer.PeerInfo;
import io.github.q7nm.spark.config.NetworkLimits;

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
                    nickname,
                    first_seen,
                    last_seen
                )
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(node_id) DO UPDATE SET
                    public_key = excluded.public_key,
                    display_name = excluded.display_name,
                    last_seen = excluded.last_seen
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, peer.nodeId());
            statement.setBytes(2, peer.publicKey());
            statement.setString(3, peer.displayName());
            statement.setString(4, peer.nickname());
            statement.setLong(5, peer.firstSeen());
            statement.setLong(6, peer.lastSeen());

            statement.executeUpdate();
        }
    }

    public boolean rememberAuthenticatedPeer(String nodeId, byte[] publicKey)
            throws SQLException {
        try (var connection = databaseManager.getConnection();
                var statement = connection.prepareStatement("""
                    INSERT INTO peers (node_id, public_key, first_seen, last_seen)
                    VALUES (?, ?, ?, ?) ON CONFLICT(node_id) DO NOTHING
                    """)) {
            long now = System.currentTimeMillis();
            statement.setString(1, nodeId);
            statement.setBytes(2, publicKey);
            statement.setLong(3, now);
            statement.setLong(4, now);
            return statement.executeUpdate() != 0;
        }
    }

    public Optional<PeerInfo> findPeerById(String nodeId)
            throws SQLException {

        String sql = """
                SELECT node_id, public_key, display_name, nickname, first_seen, last_seen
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

    public int countPeers() throws SQLException {
        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM peers");
                ResultSet result = statement.executeQuery()) {
            return result.next() ? result.getInt(1) : 0;
        }
    }

    public List<PeerInfo> findAllPeers() throws SQLException {

        String sql = """
                SELECT node_id, public_key, display_name, nickname, first_seen, last_seen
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

    public void updateNickname(String nodeId, String nickname)
            throws SQLException {

        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("Node ID must not be empty");
        }

        String normalizedNickname = nickname == null ? null : nickname.trim();

        if (normalizedNickname != null && normalizedNickname.isEmpty()) {
            normalizedNickname = null;
        }

        if (normalizedNickname != null && normalizedNickname.length() > 64) {
            throw new IllegalArgumentException("Nickname must not exceed 64 characters");
        }

        String sql = """
                UPDATE peers
                SET nickname = ?
                WHERE node_id = ?
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, normalizedNickname);
            statement.setString(2, nodeId);

            if (statement.executeUpdate() == 0) {
                throw new IllegalArgumentException("Unknown peer: " + nodeId);
            }
        }
    }

    public void saveAddress(PeerAddress address) throws SQLException {

        String sql = """
                INSERT INTO peer_addresses (
                    node_id,
                    host,
                    port,
                    last_successful,
                    announced_at,
                    signature
                )
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(node_id, host, port) DO UPDATE SET
                    last_successful = COALESCE(
                        excluded.last_successful,
                        peer_addresses.last_successful),
                    announced_at = CASE
                        WHEN excluded.announced_at >= peer_addresses.announced_at
                        THEN excluded.announced_at
                        ELSE peer_addresses.announced_at
                    END,
                    signature = CASE
                        WHEN excluded.announced_at >= peer_addresses.announced_at
                        THEN excluded.signature
                        ELSE peer_addresses.signature
                    END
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

            statement.setLong(5, address.announcedAt());
            statement.setBytes(6, address.signature());

            statement.executeUpdate();
        }
    }

    public List<PeerAddress> findAddresses(String nodeId)
            throws SQLException {

        String sql = """
                SELECT node_id, host, port, last_successful, announced_at, signature
                FROM peer_addresses
                WHERE node_id = ?
                  AND announced_at >= ?
                  AND signature IS NOT NULL
                ORDER BY announced_at DESC, last_successful DESC
                LIMIT ?
                """;

        List<PeerAddress> addresses = new ArrayList<>();

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, nodeId);
            statement.setLong(2, System.currentTimeMillis()
                    - PeerAddress.ADDRESS_TTL_MILLIS);
            statement.setInt(3, NetworkLimits.MAX_ADDRESSES_PER_PEER);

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
                            timestamp,
                            resultSet.getLong("announced_at"),
                            resultSet.getBytes("signature")));
                }
            }
        }

        return addresses;
    }

    public void deleteExpiredAddresses(long cutoff)
            throws SQLException {

        String sql = """
                DELETE FROM peer_addresses
                WHERE announced_at < ? OR signature IS NULL
                """;

        try (Connection connection = databaseManager.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setLong(1, cutoff);
            statement.executeUpdate();
        }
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
                resultSet.getString("nickname"),
                resultSet.getLong("first_seen"),
                resultSet.getLong("last_seen"));
    }
}
