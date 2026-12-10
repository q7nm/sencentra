package io.github.q7nm.sencentra.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("unit")
final class AppPathsTest {

    @TempDir
    Path home;

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "  ", "relative/data", "../local", "bad\u0000path" })
    void ignoresInvalidXdgDataHomes(@Nullable String value) {
        assertEquals(home.resolve(".local").resolve("share").resolve("sencentra"),
                AppPaths.resolveXdgDataDirectory(home.toString(), value));
    }

    @Test
    void retainsAbsoluteXdgDataHomeEvenWhenItDoesNotExistYet() {
        Path base = home.resolve("custom");
        assertEquals(base.resolve("sencentra"), AppPaths.resolveXdgDataDirectory(home.toString(), base.toString()));
    }
}
