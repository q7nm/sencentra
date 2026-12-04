package io.github.q7nm.sencentra.storage.directory;

import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.peer.DirectoryEntry;
import io.github.q7nm.sencentra.peer.PeerAddress;
import io.github.q7nm.sencentra.peer.PeerInfo;
import io.github.q7nm.sencentra.config.NetworkLimits;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.sqlite.Function;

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

    public List<DirectoryEntry> directoryPage(String localId, boolean saved,
            String query, int limit, int offset) throws SQLException {
        if (limit < 1 || limit > 500 || offset < 0)
            throw new IllegalArgumentException("Invalid directory page");
        return readDirectory(localId, saved, query, limit, offset);
    }

    public List<DirectoryEntry> contactsPrefix(String localId, String query, int limit) throws SQLException {
        if (limit < 1)
            throw new IllegalArgumentException("Invalid directory limit");
        return readDirectory(localId, true, query, limit, 0);
    }

    public List<DirectoryEntry> discoveredPrefix(String localId, String query, int limit) throws SQLException {
        if (limit < 1)
            throw new IllegalArgumentException("Invalid directory limit");
        return readDirectory(localId, false, query, limit, 0);
    }

    private List<DirectoryEntry> readDirectory(String localId, boolean saved,
            String query, int limit, int offset) throws SQLException {
        if (query != null && query.length() > 256)
            throw new IllegalArgumentException("Invalid directory query");
        String term = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        String source = saved
                ? "contacts c LEFT JOIN peers p ON p.node_id=c.node_id"
                : "peers p LEFT JOIN contacts c ON c.node_id=p.node_id";
        String id = saved ? "c.node_id" : "p.node_id";
        String sql = "SELECT " + id + " AS id,p.display_name,c.nickname,c.node_id IS NOT NULL AS saved,"
                + "p.node_id IS NOT NULL AS discovered,c.manual_host,c.manual_port FROM " + source
                + " WHERE " + id + "<>? " + (saved ? "" : "AND c.node_id IS NULL ")
                + "AND (?='' OR instr(sencentra_fold(" + id + "),?)>0 OR instr(sencentra_fold(p.display_name),?)>0"
                + " OR instr(sencentra_fold(c.nickname),?)>0)"
                + " ORDER BY sencentra_fold(COALESCE(NULLIF(trim(c.nickname),''),NULLIF(trim(p.display_name),'')," + id
                + ")),"
                + id + " LIMIT ? OFFSET ?";
        var entries = new ArrayList<DirectoryEntry>();
        try (var connection = databaseManager.getConnection()) {
            Function.create(connection, "sencentra_fold", new Function() {
                @Override
                protected void xFunc() throws SQLException {
                    String value = value_text(0);
                    result(value == null ? "" : value.toLowerCase(Locale.ROOT));
                }
            });
            try (var statement = connection.prepareStatement(sql)) {
                statement.setString(1, localId);
                for (int i = 2; i <= 5; i++)
                    statement.setString(i, term);
                statement.setInt(6, limit);
                statement.setInt(7, offset);
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        int port = rows.getInt(7);
                        Integer manualPort = rows.wasNull() ? null : port;
                        entries.add(new DirectoryEntry(rows.getString(1), rows.getString(2),
                                rows.getString(3), rows.getBoolean(4), rows.getBoolean(5), false,
                                rows.getString(6), manualPort));
                    }
                }
            }
        }
        return List.copyOf(entries);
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
                ORDER BY last_seen DESC, rowid ASC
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
                statement.setNull(4, Types.BIGINT);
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
                ORDER BY announced_at DESC, last_successful DESC, id ASC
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

                    addresses.add(mapAddress(resultSet));
                }
            }
        }

        return addresses;
    }

    public record AnnouncedAddress(PeerInfo peer, PeerAddress address) {
    }

    public List<AnnouncedAddress> findAnnouncedAddresses(String localId) throws SQLException {
        String sql = """
                WITH ranked AS (
                    SELECT a.*,ROW_NUMBER() OVER(PARTITION BY a.node_id
                        ORDER BY a.announced_at DESC,a.last_successful DESC,a.id ASC) AS position
                    FROM peer_addresses a
                    WHERE a.node_id<>? AND a.announced_at>=? AND a.signature IS NOT NULL
                )
                SELECT p.node_id,p.public_key,p.display_name,p.nickname,p.first_seen,p.last_seen,
                    a.host,a.port,a.last_successful,a.announced_at,a.signature
                FROM peers p JOIN ranked a ON a.node_id=p.node_id
                WHERE a.position<=?
                ORDER BY p.last_seen DESC,p.rowid ASC,a.position ASC
                """;
        var addresses = new ArrayList<AnnouncedAddress>();
        try (var connection = databaseManager.getConnection();
                var query = connection.prepareStatement(sql)) {
            query.setString(1, localId);
            query.setLong(2, System.currentTimeMillis() - PeerAddress.ADDRESS_TTL_MILLIS);
            query.setInt(3, NetworkLimits.MAX_ADDRESSES_PER_PEER);
            try (var rows = query.executeQuery()) {
                while (rows.next())
                    addresses.add(new AnnouncedAddress(mapPeer(rows), mapAddress(rows)));
            }
        }
        return addresses;
    }

    private PeerAddress mapAddress(ResultSet row) throws SQLException {
        long successful = row.getLong("last_successful");
        Long timestamp = row.wasNull() ? null : successful;
        return new PeerAddress(row.getString("node_id"), row.getString("host"), row.getInt("port"),
                timestamp, row.getLong("announced_at"), row.getBytes("signature"));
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
