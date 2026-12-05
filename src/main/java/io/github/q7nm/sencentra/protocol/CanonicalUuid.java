package io.github.q7nm.sencentra.protocol;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

public final class CanonicalUuid {
    private CanonicalUuid() {
    }

    /**
     * Tests the parsed UUID's canonical lowercase representation, preserving the
     * parser's exception for malformed input and null.
     */
    public static boolean matchesParsed(String value) {
        return UUID.fromString(value).toString().equals(value);
    }

    /** Returns false for absent, malformed or non-canonical IDs. */
    public static boolean isValid(@Nullable String value) {
        if (value == null || value.length() != 36)
            return false;
        try {
            return matchesParsed(value);
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }
}
