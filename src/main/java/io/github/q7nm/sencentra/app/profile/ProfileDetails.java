package io.github.q7nm.sencentra.app.profile;

import io.github.q7nm.sencentra.config.ProfileLimits;

import java.util.Arrays;
import java.util.Objects;

public record ProfileDetails(String description, String status, byte[] avatar,
        Visibility visibility, long revision) {

    public enum Visibility {

        LOCAL, CONTACTS, PUBLIC
    }

    public static final int MAX_AVATAR_BYTES = ProfileLimits.MAX_AVATAR_BYTES;

    public ProfileDetails {
        description = normalize(description, ProfileLimits.MAX_DESCRIPTION_CODE_POINTS, true);
        status = normalize(status, ProfileLimits.MAX_STATUS_CODE_POINTS, false);
        if (visibility == null || revision < 0
                || (avatar != null && (avatar.length == 0 || avatar.length > MAX_AVATAR_BYTES)))
            throw new IllegalArgumentException("Invalid profile details");
        avatar = avatar == null ? null : avatar.clone();
    }

    @Override
    public byte[] avatar() {
        return avatar == null ? null : avatar.clone();
    }

    public boolean hasAvatar() {
        return avatar != null;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ProfileDetails value
                && Objects.equals(description, value.description)
                && Objects.equals(status, value.status)
                && Arrays.equals(avatar, value.avatar)
                && visibility == value.visibility && revision == value.revision;
    }

    @Override
    public int hashCode() {
        return 31 * Objects.hash(description, status, visibility, revision) + Arrays.hashCode(avatar);
    }

    public static ProfileDetails defaults() {
        return new ProfileDetails(null, null, null, Visibility.CONTACTS, 0);
    }

    private static String normalize(String value, int max, boolean multiline) {
        if (value == null || value.isBlank())
            return null;
        value = value.strip();
        if (value.codePointCount(0, value.length()) > max
                || value.codePoints().anyMatch(c -> (Character.isISOControl(c) && !(multiline && c == '\n'))
                        || c >= 0xd800 && c <= 0xdfff))
            throw new IllegalArgumentException("Invalid profile text");
        return value;
    }
}
