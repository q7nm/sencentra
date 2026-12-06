package io.github.q7nm.sencentra.app.profile;

import io.github.q7nm.sencentra.config.ProfileLimits;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

public final class ProfileService {

    public static final String SETTING = "profile_details_v1";
    private final String nodeId;
    private final SettingsStorage settings;
    private final VaultManager vault;
    private final Runnable changed;
    private ProfileDetails current;

    public ProfileService(String nodeId, SettingsStorage settings, VaultManager vault, Runnable changed)
            throws SQLException, IOException, GeneralSecurityException {
        if (nodeId == null || !NodeIdentity.isCanonicalId(nodeId))
            throw new IllegalArgumentException("Invalid node ID");
        this.nodeId = nodeId;
        this.settings = Objects.requireNonNull(settings);
        this.vault = Objects.requireNonNull(vault);
        this.changed = Objects.requireNonNull(changed);
        var stored = settings.findSetting(SETTING);
        current = stored.isEmpty() ? ProfileDetails.defaults() : decodeStored(stored.get());
    }

    public synchronized ProfileDetails get() {
        return current;
    }

    public synchronized ProfileDetails updateText(String description, String status,
            ProfileDetails.Visibility visibility)
            throws SQLException, IOException, GeneralSecurityException {
        return save(new ProfileDetails(description, status, current.avatar(), visibility, nextRevision()));
    }

    public synchronized ProfileDetails importAvatar(Path path)
            throws SQLException, IOException, GeneralSecurityException {
        byte[] image = ImageCompression.profileAvatar(path);
        try {
            return save(new ProfileDetails(current.description(), current.status(), image, current.visibility(),
                    nextRevision()));
        } finally {
            Arrays.fill(image, (byte) 0);
        }
    }

    public synchronized ProfileDetails clearAvatar() throws SQLException, IOException, GeneralSecurityException {
        return save(new ProfileDetails(current.description(), current.status(), null, current.visibility(),
                nextRevision()));
    }

    private long nextRevision() {
        return Math.max(Math.addExact(current.revision(), 1), System.currentTimeMillis());
    }

    private ProfileDetails save(ProfileDetails next) throws SQLException, IOException, GeneralSecurityException {
        byte[] plain = encode(next), key = null, sealed = null;
        try {
            key = vault.deriveKey("profile-details-v1");
            try (var crypto = new HistoryEncryptionService(key)) {
                sealed = crypto.encrypt(plain, SETTING, nodeId, nodeId);
            }
            settings.saveSetting(SETTING, Base64.getEncoder().encodeToString(sealed));
            current = next;
        } finally {
            wipe(plain);
            wipe(key);
            wipe(sealed);
        }
        try {
            changed.run();
        } catch (RuntimeException ignored) {
        }
        return next;
    }

    private ProfileDetails decodeStored(String value) throws IOException, GeneralSecurityException {
        if (value.length() > ProfileLimits.MAX_STORED_CHARS)
            throw new IOException("Profile setting exceeds limit");
        byte[] key = null, sealed = null, plain = null;
        try {
            sealed = Base64.getDecoder().decode(value);
            key = vault.deriveKey("profile-details-v1");
            try (var crypto = new HistoryEncryptionService(key)) {
                plain = crypto.decrypt(sealed, SETTING, nodeId, nodeId);
            }
            return decode(plain);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid stored profile", e);
        } finally {
            wipe(key);
            wipe(sealed);
            wipe(plain);
        }
    }

    private static byte[] encode(ProfileDetails value) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeInt(1);
            out.writeLong(value.revision());
            out.writeUTF(value.visibility().name());
            out.writeUTF(value.description() == null ? "" : value.description());
            out.writeUTF(value.status() == null ? "" : value.status());
            byte[] avatar = value.avatar();
            try {
                out.writeInt(avatar == null ? 0 : avatar.length);
                if (avatar != null)
                    out.write(avatar);
            } finally {
                wipe(avatar);
            }
        }
        return buffer.toByteArray();
    }

    private static ProfileDetails decode(byte[] bytes) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != 1)
                throw new IOException("Unsupported profile format");
            long revision = in.readLong();
            var visibility = ProfileDetails.Visibility.valueOf(in.readUTF());
            String description = in.readUTF(), status = in.readUTF();
            int size = in.readInt();
            if (size < 0 || size > ProfileDetails.MAX_AVATAR_BYTES)
                throw new IOException("Invalid avatar size");
            byte[] avatar = size == 0 ? null : new byte[size];
            try {
                if (avatar != null) {
                    in.readFully(avatar);
                    ImageCompression.validateProfileAvatar(avatar);
                }
                if (in.read() != -1)
                    throw new IOException("Trailing profile bytes");
                return new ProfileDetails(description, status, avatar, visibility, revision);
            } finally {
                wipe(avatar);
            }
        }
    }

    private static void wipe(byte[] value) {
        if (value != null)
            Arrays.fill(value, (byte) 0);
    }
}
