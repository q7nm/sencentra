package io.github.q7nm.sencentra.app;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.github.q7nm.sencentra.config.AppPaths;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

public final class ProfileAccessCheck {

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    private static char[] password() {
        return "sencentra-profile-test-password".toCharArray();
    }

    private static boolean cleared(char[] value) {
        return Arrays.equals(value, new char[value.length]);
    }

    @FunctionalInterface
    private interface Operation {

        void run() throws Exception;
    }

    private static void reject(Class<? extends Exception> type, Operation operation) throws Exception {
        try {
            operation.run();
        } catch (Exception failure) {
            if (!type.isInstance(failure))
                throw failure;
            return;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private static void checkWorkerShutdown(ProfileAccess profile, NodeRuntime runtime) throws Exception {
        var result = new CompletableFuture<Boolean>();
        Runnable unsubscribe = runtime.subscribe(event -> {
            try {
                reject(IllegalStateException.class, runtime::close);
                reject(IllegalStateException.class, profile::closeRuntime);
                reject(IllegalStateException.class, profile::close);
                result.complete(true);
            } catch (Exception | AssertionError failure) {
                result.completeExceptionally(failure);
            }
        });
        try {
            runtime.setLanDiscoveryEnabled(false);
            check(Boolean.TRUE.equals(result.get(5, TimeUnit.SECONDS)), "Core worker shutdown guard failed");
            check(runtime.isRunning(), "Rejected worker shutdown stopped the runtime");
        } finally {
            unsubscribe.run();
        }
    }

    private static void checkRetainedProfile() throws Exception {
        var cause = new IllegalStateException("Injected GUI shutdown failure");
        try (ProfileAccess retained = ProfileAccess.open()) {
            retained.retainAfterShutdownFailure(cause);
            reject(IllegalStateException.class, retained::needsCreation);
            reject(IllegalStateException.class, retained::closeRuntime);
            reject(IOException.class, () -> {
                try (ProfileAccess duplicate = ProfileAccess.open()) {
                    duplicate.needsCreation();
                }
            });
        } catch (IllegalStateException failure) {
            check(failure.getCause() == cause, "Shutdown failure cause lost");
            reject(IOException.class, () -> {
                try (ProfileAccess duplicate = ProfileAccess.open()) {
                    duplicate.needsCreation();
                }
            });
            return;
        }
        throw new AssertionError("Profile released after failed shutdown");
    }

    public static void main(String[] args) throws Exception {
        Path expected = Path.of(args[0]).toAbsolutePath().normalize();
        check(AppPaths.getDataDirectory().toAbsolutePath().normalize().equals(expected) && !Files.exists(expected),
                "Test profile must be new and isolated");
        String nodeId;
        NodeRuntime running;
        int port;
        try (ProfileAccess profile = ProfileAccess.open()) {
            check(profile.needsCreation(), "New profile expected");
            reject(IOException.class, () -> {
                try (ProfileAccess duplicate = ProfileAccess.open()) {
                    duplicate.needsCreation();
                }
            });
            reject(IllegalStateException.class, profile::startRuntime);

            try (ServerSocket occupied = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
                port = occupied.getLocalPort();
                char[] secret = password(), confirmation = password();
                NodeRuntime failed = profile.createRuntime(secret, confirmation, true, port, "127.0.0.1", "127.0.0.1");
                nodeId = failed.getNodeId();
                check(cleared(secret) && cleared(confirmation), "Password arrays not cleared");
                reject(IOException.class, profile::startRuntime);
                profile.closeRuntime();
                check(!failed.isRunning(), "Failed runtime remains running");
            }

            var database = new DatabaseManager();
            new SettingsStorage(database).saveSetting("lan_discovery_enabled", "false");
            char[] wrong = "sencentra-wrong-test-password".toCharArray();
            reject(GeneralSecurityException.class,
                    () -> profile.createRuntime(wrong, null, true, port, "127.0.0.1", "127.0.0.1"));
            check(cleared(wrong), "Rejected password not cleared");

            running = profile.createRuntime(password(), null, true, port, "127.0.0.1", "127.0.0.1");
            check(running.getNodeId().equals(nodeId), "Identity changed after retry");
            char[] repeated = password();
            reject(IllegalStateException.class,
                    () -> profile.createRuntime(repeated, null, true, port, "127.0.0.1", "127.0.0.1"));
            check(cleared(repeated), "Duplicate runtime password not cleared");
            profile.startRuntime();
            check(running.isRunning(), "Runtime did not start after retry");
            checkWorkerShutdown(profile, running);
            reject(IllegalStateException.class,
                    () -> profile.restore(expected.resolve("unused"), null, null, null, false));
        }
        check(!running.isRunning(), "Profile close did not stop runtime");
        try (ProfileAccess reopened = ProfileAccess.open()) {
            check(!reopened.needsCreation(), "Profile did not persist");
            NodeRuntime next = reopened.createRuntime(password(), null, true, port, "127.0.0.1", "127.0.0.1");
            check(next.getNodeId().equals(nodeId), "Identity changed after reopening");
            reopened.startRuntime();
            check(next.isRunning(), "Profile port or lock not released");
        }
        checkRetainedProfile();
        System.out.println("Sencentra profile ownership, failed startup recovery and lifecycle checks passed");
    }
}
