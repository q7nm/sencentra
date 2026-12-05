package io.github.q7nm.sencentra.storage.offline;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.storage.DatabaseManager;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService.PublicBundle;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

public final class OfflineKeyStorage {

    private final DatabaseManager database;

    public OfflineKeyStorage(DatabaseManager database) {
        this.database = Objects.requireNonNull(database);
    }

    public Optional<PublicBundle> find(String nodeId)
            throws SQLException, GeneralSecurityException, IOException {
        validateNodeId(nodeId);
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT node_id, identity_key, encryption_key, signature
                        FROM offline_peer_keys WHERE node_id=?
                        """)) {
            query.setString(1, nodeId);
            try (var result = query.executeQuery()) {
                if (!result.next())
                    return Optional.empty();
                var bundle = read(result);
                OfflineEncryptionService.verifyBundle(bundle, nodeId);
                return Optional.of(bundle);
            }
        }
    }

    public boolean remember(PublicBundle bundle)
            throws SQLException, GeneralSecurityException, IOException {
        Objects.requireNonNull(bundle);
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT 1 FROM offline_peer_keys WHERE node_id=?
                        """)) {
            query.setString(1, bundle.nodeId());
            try (var result = query.executeQuery()) {
                if (result.next())
                    return false;
            }
        }

        OfflineEncryptionService.verifyBundle(bundle, bundle.nodeId());
        try (var connection = database.getConnection();
                var insert = connection.prepareStatement("""
                        INSERT INTO offline_peer_keys(node_id, identity_key, encryption_key, signature)
                        SELECT node_id, ?, ?, ? FROM peers
                        WHERE node_id=? AND public_key=?
                            AND (SELECT COUNT(*) FROM offline_peer_keys)<?
                        ON CONFLICT(node_id) DO NOTHING
                        """)) {
            insert.setBytes(1, bundle.identityKey());
            insert.setBytes(2, bundle.encryptionKey());
            insert.setBytes(3, bundle.signature());
            insert.setString(4, bundle.nodeId());
            insert.setBytes(5, bundle.identityKey());
            insert.setInt(6, NetworkLimits.MAX_GOSSIP_PEERS);
            return insert.executeUpdate() == 1;
        }
    }

    public List<PublicBundle> list() throws SQLException {
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT k.node_id, k.identity_key, k.encryption_key, k.signature
                        FROM offline_peer_keys k JOIN peers p ON p.node_id=k.node_id
                        WHERE k.identity_key=p.public_key ORDER BY k.node_id LIMIT ?
                        """)) {
            query.setInt(1, NetworkLimits.MAX_GOSSIP_PEERS);
            try (var result = query.executeQuery()) {
                var bundles = new ArrayList<PublicBundle>();
                while (result.next())
                    bundles.add(read(result));
                return List.copyOf(bundles);
            }
        }
    }

    private static PublicBundle read(ResultSet result) throws SQLException {
        return new PublicBundle(result.getString("node_id"), result.getBytes("identity_key"),
                result.getBytes("encryption_key"), result.getBytes("signature"));
    }

    private static void validateNodeId(String nodeId) {
        if (nodeId == null || !NodeIdentity.isCanonicalId(nodeId)) {
            throw new IllegalArgumentException("Invalid offline node ID");
        }
    }
}
