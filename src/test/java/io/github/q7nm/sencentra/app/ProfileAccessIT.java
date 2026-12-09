package io.github.q7nm.sencentra.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.config.ProfileLock;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

@Tag("integration")
@Tag("vault")
@Timeout(180)
final class ProfileAccessIT {

    private static char[] password() {
        return "sencentra-profile-test-password".toCharArray();
    }

    private static boolean cleared(char[] value) {
        return Arrays.equals(value, new char[value.length]);
    }

    private static void checkWorkerShutdown(ProfileAccess profile, NodeRuntime runtime) throws Exception {
        var result = new CompletableFuture<Boolean>();
        Runnable unsubscribe = runtime.subscribe(event -> {
            try {
                assertThrows(IllegalStateException.class, runtime::close);
                assertThrows(IllegalStateException.class, profile::closeRuntime);
                assertThrows(IllegalStateException.class, profile::close);
                result.complete(true);
            } catch (Exception | AssertionError failure) {
                result.completeExceptionally(failure);
            }
        });
        try {
            runtime.setLanDiscoveryEnabled(false);
            assertTrue(Boolean.TRUE.equals(result.get(5, TimeUnit.SECONDS)), "Core worker shutdown guard failed");
            assertTrue(runtime.isRunning(), "Rejected worker shutdown stopped the runtime");
        } finally {
            unsubscribe.run();
        }
    }

    @Test
    void createsAndSecuresProfileFilesOnPosix(@TempDir Path home) throws Exception {
        assumeTrue(Files.getFileStore(home).supportsFileAttributeView("posix"));
        Path profile = home.resolve("profile");
        Path keys = profile.resolve("keys");
        Path database = profile.resolve("sencentra.db");
        var directories = Set.of(profile, keys);
        var files = Set.of(database, profile.resolve("sencentra.db-wal"), profile.resolve("sencentra.db-shm"),
                keys.resolve("vault.bin"), keys.resolve("identity.bin"));
        var directoryMode = PosixFilePermissions.fromString("rwx------");
        var fileMode = PosixFilePermissions.fromString("rw-------");
        try (var access = ProfileAccess.open(profile)) {
            access.createRuntime(password(), password(), true, null, "127.0.0.1", "127.0.0.1");
            try (var connection = new DatabaseManager(database).getConnection();
                    var statement = connection.createStatement()) {
                statement.execute("INSERT INTO settings(setting_key,setting_value) VALUES('permission_fixture','ok')");
                for (Path path : directories)
                    assertEquals(directoryMode, Files.getPosixFilePermissions(path), path.toString());
                for (Path path : files)
                    assertEquals(fileMode, Files.getPosixFilePermissions(path), path.toString());
            }
        }

        try (var connection = new DatabaseManager(database).getConnection();
                var statement = connection.createStatement()) {
            statement.execute("UPDATE settings SET setting_value='legacy' WHERE setting_key='permission_fixture'");
            for (Path path : directories)
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
            for (Path path : files)
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"));
            try (var access = ProfileAccess.open(profile)) {
                assertTrue(access.exists());
                for (Path path : directories)
                    assertEquals(directoryMode, Files.getPosixFilePermissions(path), path.toString());
                for (Path path : files)
                    assertEquals(fileMode, Files.getPosixFilePermissions(path), path.toString());
            }
        }
    }

    @Test
    void failedShutdownRetainsProfileLock(@TempDir Path root) throws Exception {
        Path path = root.resolve("profile");
        var retained = ProfileAccess.open(path);
        var cause = new IllegalStateException("Injected GUI shutdown failure");
        retained.retainAfterShutdownFailure(cause);
        try {
            assertThrows(IllegalStateException.class, retained::needsCreation);
            assertThrows(IllegalStateException.class, retained::closeRuntime);
            assertThrows(IOException.class, () -> {
                try (var duplicate = ProfileAccess.open(path)) {
                    duplicate.needsCreation();
                }
            });
            var failure = assertThrows(IllegalStateException.class, retained::close);
            assertTrue(failure.getCause() == cause, "Shutdown failure cause lost");
            assertThrows(IOException.class, () -> {
                try (var duplicate = ProfileAccess.open(path)) {
                    duplicate.needsCreation();
                }
            });
        } finally {
            var lock = ProfileAccess.class.getDeclaredField("profileLock");
            lock.setAccessible(true);
            var retainedProfiles = ProfileAccess.class.getDeclaredField("FAILED_SHUTDOWNS");
            retainedProfiles.setAccessible(true);
            ((Set<?>) retainedProfiles.get(null)).remove(retained);
            ((ProfileLock) lock.get(retained)).close();
        }
    }

    @Test
    void recoversFailedStartupAndReopensLockedProfile(@TempDir Path home) throws Exception {
        Path expected = home.resolve("profile");
        assertTrue(!Files.exists(expected), "Test profile must be new and isolated");
        String nodeId;
        NodeRuntime running;
        int port;
        try (ProfileAccess profile = ProfileAccess.open(expected)) {
            assertTrue(profile.needsCreation(), "New profile expected");
            assertThrows(IOException.class, () -> {
                try (ProfileAccess duplicate = ProfileAccess.open(expected)) {
                    duplicate.needsCreation();
                }
            });
            assertThrows(IllegalStateException.class, profile::startRuntime);

            try (ServerSocket occupied = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
                port = occupied.getLocalPort();
                char[] secret = password(), confirmation = password();
                NodeRuntime failed = profile.createRuntime(secret, confirmation, true, port, "127.0.0.1", "127.0.0.1");
                nodeId = failed.getNodeId();
                assertTrue(cleared(secret) && cleared(confirmation), "Password arrays not cleared");
                assertThrows(IOException.class, profile::startRuntime);
                profile.closeRuntime();
                assertTrue(!failed.isRunning(), "Failed runtime remains running");
            }

            var database = new DatabaseManager(expected.resolve("sencentra.db"));
            new SettingsStorage(database).saveSetting("lan_discovery_enabled", "false");
            char[] wrong = "sencentra-wrong-test-password".toCharArray();
            assertThrows(GeneralSecurityException.class,
                    () -> profile.createRuntime(wrong, null, true, port, "127.0.0.1", "127.0.0.1"));
            assertTrue(cleared(wrong), "Rejected password not cleared");

            running = profile.createRuntime(password(), null, true, port, "127.0.0.1", "127.0.0.1");
            assertTrue(running.getNodeId().equals(nodeId), "Identity changed after retry");
            char[] repeated = password();
            assertThrows(IllegalStateException.class,
                    () -> profile.createRuntime(repeated, null, true, port, "127.0.0.1", "127.0.0.1"));
            assertTrue(cleared(repeated), "Duplicate runtime password not cleared");
            profile.startRuntime();
            assertTrue(running.isRunning(), "Runtime did not start after retry");
            checkWorkerShutdown(profile, running);
            assertThrows(IllegalStateException.class,
                    () -> profile.restore(expected.resolve("unused"), null, null, null, false));
        }
        assertTrue(!running.isRunning(), "Profile close did not stop runtime");
        try (ProfileAccess reopened = ProfileAccess.open(expected)) {
            assertTrue(!reopened.needsCreation(), "Profile did not persist");
            NodeRuntime next = reopened.createRuntime(password(), null, true, port, "127.0.0.1", "127.0.0.1");
            assertTrue(next.getNodeId().equals(nodeId), "Identity changed after reopening");
            reopened.startRuntime();
            assertTrue(next.isRunning(), "Profile port or lock not released");
        }

    }
}
