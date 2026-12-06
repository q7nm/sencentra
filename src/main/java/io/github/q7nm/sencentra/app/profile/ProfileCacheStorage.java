package io.github.q7nm.sencentra.app.profile;

import io.github.q7nm.sencentra.config.ProfileLimits;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import java.util.ArrayList;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

public final class ProfileCacheStorage {

    private static final String PREFIX = "profile_cache_v1_";
    private static final String PATTERN = PREFIX + "*";
    private static final int CAPACITY = 256;
    private final DatabaseManager database;
    private final VaultManager vault;
    private final String localId;

    public ProfileCacheStorage(DatabaseManager database, VaultManager vault, String localId) {
        this.database = database;
        this.vault = vault;
        this.localId = localId;
    }

    public Map<String, ProfileDetails> load(Predicate<String> blocked) throws SQLException {
        var entries = new LinkedHashMap<String, ProfileDetails>();
        var invalid = new ArrayList<String>();
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("""
                        SELECT setting_key,setting_value FROM (
                            SELECT rowid,setting_key,setting_value FROM settings
                            WHERE setting_key GLOB ? ORDER BY rowid DESC LIMIT ?
                        ) ORDER BY rowid ASC
                        """)) {
            query.setString(1, PATTERN);
            query.setInt(2, CAPACITY);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String key = rows.getString(1), peer = key.substring(PREFIX.length());
                    if (!valid(peer) || blocked.test(peer)) {
                        invalid.add(key);
                        continue;
                    }
                    try {
                        var profile = decode(peer, rows.getString(2));
                        if (profile.isPresent())
                            entries.put(peer, profile.orElseThrow());
                        else
                            invalid.add(key);
                    } catch (IOException | GeneralSecurityException | RuntimeException error) {
                        invalid.add(key);
                    }
                }
            }
        }
        for (String key : invalid) {
            try {
                deleteKey(key);
            } catch (SQLException error) {
                System.err.println("[sencentra] Invalid remote profile cache entry could not be removed");
            }
        }
        return entries;
    }

    public void save(String peer, ProfileDetails details) throws SQLException, IOException, GeneralSecurityException {
        if (!valid(peer))
            throw new IllegalArgumentException("Invalid cached profile peer");
        byte[] plain = ProfileWire.encode(Optional.of(details)), key = null, sealed = null;
        try {
            key = vault.deriveKey("remote-profile-cache-v1");
            try (var crypto = new HistoryEncryptionService(key)) {
                sealed = crypto.encrypt(plain, PREFIX, peer, localId);
            }
            String encoded = Base64.getEncoder().encodeToString(sealed);
            try (var connection = database.getConnection()) {
                connection.setAutoCommit(false);
                try (var write = connection
                        .prepareStatement("INSERT OR REPLACE INTO settings(setting_key,setting_value) VALUES(?,?)");
                        var trim = connection.prepareStatement("""
                                DELETE FROM settings WHERE setting_key GLOB ? AND rowid NOT IN (
                                    SELECT rowid FROM settings WHERE setting_key GLOB ? ORDER BY rowid DESC LIMIT ?
                                )
                                """)) {
                    write.setString(1, PREFIX + peer);
                    write.setString(2, encoded);
                    write.executeUpdate();
                    trim.setString(1, PATTERN);
                    trim.setString(2, PATTERN);
                    trim.setInt(3, CAPACITY);
                    trim.executeUpdate();
                    connection.commit();
                } catch (SQLException error) {
                    connection.rollback();
                    throw error;
                }
            }
        } finally {
            wipe(plain);
            wipe(key);
            wipe(sealed);
        }
    }

    public void remove(String peer) throws SQLException {
        if (!valid(peer))
            throw new IllegalArgumentException("Invalid cached profile peer");
        deleteKey(PREFIX + peer);
    }

    private void deleteKey(String key) throws SQLException {
        try (var connection = database.getConnection();
                var delete = connection.prepareStatement("DELETE FROM settings WHERE setting_key=?")) {
            delete.setString(1, key);
            delete.executeUpdate();
        }
    }

    private Optional<ProfileDetails> decode(String peer, String encoded) throws IOException, GeneralSecurityException {
        if (encoded.length() > ProfileLimits.MAX_STORED_CHARS)
            throw new IOException("Cached profile exceeds limit");
        byte[] key = null, sealed = null, plain = null;
        try {
            key = vault.deriveKey("remote-profile-cache-v1");
            sealed = Base64.getDecoder().decode(encoded);
            try (var crypto = new HistoryEncryptionService(key)) {
                plain = crypto.decrypt(sealed, PREFIX, peer, localId);
            }
            return ProfileWire.decode(plain);
        } finally {
            wipe(key);
            wipe(sealed);
            wipe(plain);
        }
    }

    private boolean valid(String peer) {
        return peer != null && NodeIdentity.isCanonicalId(peer) && !peer.equals(localId);
    }

    private static void wipe(byte[] value) {
        if (value != null)
            Arrays.fill(value, (byte) 0);
    }
}
