package io.github.q7nm.sencentra.app.profile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Optional;

import io.github.q7nm.sencentra.config.ProfileLimits;
import io.github.q7nm.sencentra.files.image.ImageCompression;

public final class ProfileWire {

    private ProfileWire() {
    }

    public static Optional<ProfileDetails> permitted(ProfileDetails profile, boolean contact) {
        return switch (profile.visibility()) {
            case LOCAL -> Optional.empty();
            case CONTACTS -> contact ? Optional.of(profile) : Optional.empty();
            case PUBLIC -> Optional.of(profile);
        };
    }

    public static byte[] encode(Optional<ProfileDetails> profile) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeByte(1);
            out.writeBoolean(profile.isPresent());
            if (profile.isPresent()) {
                var value = profile.get();
                out.writeLong(value.revision());
                out.writeUTF(value.description() == null ? "" : value.description());
                out.writeUTF(value.status() == null ? "" : value.status());
                byte[] avatar = value.avatar();
                try {
                    out.writeInt(avatar == null ? 0 : avatar.length);
                    if (avatar != null)
                        out.write(avatar);
                } finally {
                    if (avatar != null)
                        Arrays.fill(avatar, (byte) 0);
                }
            }
        }
        return buffer.toByteArray();
    }

    public static Optional<ProfileDetails> decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length > ProfileLimits.MAX_PLAINTEXT_BYTES)
            throw new IOException("Invalid profile response size");
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readUnsignedByte() != 1)
                throw new IOException("Unsupported profile response");
            int allowed = in.readUnsignedByte();
            if (allowed == 0) {
                if (in.read() != -1)
                    throw new IOException("Invalid denied profile response");
                return Optional.empty();
            }
            if (allowed != 1)
                throw new IOException("Invalid profile response flag");
            long revision = in.readLong();
            String description = in.readUTF(), status = in.readUTF();
            if (description.codePointCount(0, description.length()) > ProfileLimits.MAX_DESCRIPTION_CODE_POINTS
                    || status.codePointCount(0, status.length()) > ProfileLimits.MAX_STATUS_CODE_POINTS)
                throw new IOException("Invalid profile text size");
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
                    throw new IOException("Trailing profile response");
                return Optional.<ProfileDetails>of(
                        new ProfileDetails(description, status, avatar, ProfileDetails.Visibility.LOCAL, revision));
            } finally {
                if (avatar != null)
                    Arrays.fill(avatar, (byte) 0);
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid profile response", e);
        }
    }
}
