package io.github.q7nm.sencentra.config;

public final class ProfileLimits {

    public static final int MAX_AVATAR_EDGE = 512;
    public static final int MAX_AVATAR_BYTES = 384 * 1024;
    public static final int MAX_DESCRIPTION_CODE_POINTS = 500;
    public static final int MAX_STATUS_CODE_POINTS = 80;
    public static final int MAX_PLAINTEXT_BYTES = MAX_AVATAR_BYTES + 7 * 1024;
    public static final int MAX_CIPHERTEXT_BYTES = MAX_PLAINTEXT_BYTES + 29;
    public static final int MAX_STORED_CHARS = 4 * ((MAX_CIPHERTEXT_BYTES + 2) / 3);

    private ProfileLimits() {
    }
}
