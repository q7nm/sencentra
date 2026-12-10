package io.github.q7nm.sencentra.app;

import static io.github.q7nm.sencentra.app.LoopbackNode.HOST;
import static io.github.q7nm.sencentra.app.LoopbackNode.PASSWORD;
import static io.github.q7nm.sencentra.app.LoopbackNode.deliver;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Tag("integration")
@Tag("cli")
@Timeout(240)
final class PackagedCliIT {

    private static final String CHANGED = "sencentra-recovered-test-password";

    @TempDir
    Path root;

    @Test
    void helpAndInvalidFlagsAreUserFacingAndLeaveProfileUntouched() throws Exception {
        Path path = Path.of(Objects.requireNonNull(System.getProperty("sencentra.test.jar"),
                "Failsafe requires the packaged application"));
        try (var jar = new JarFile(path.toFile())) {
            var icons = jar.getJarEntry("sencentra-icons.gresource");
            assertTrue(icons != null && icons.getSize() > 0, "The packaged JAR must include the icon bundle");
        }
        var help = run("", "--help");
        assertEquals(0, help.exit(), help.output());
        assertTrue(help.output().contains("--restore"));
        var invalid = run("", "--no-such-option");
        assertNotEquals(0, invalid.exit(), invalid.output());
        assertFalse(Files.exists(profile()));
    }

    @Test
    @Tag("vault")
    void passwordPromptsRejectMismatchesAndWrongSecretsWithoutExposingThem() throws Exception {
        Path vault = profile().resolve("keys/vault.bin");
        Path identity = profile().resolve("keys/identity.bin");
        var initialized = console(List.of(PASSWORD, PASSWORD, "quit"));
        assertEquals(0, initialized.exit(), initialized.output());
        byte[] before = Files.readAllBytes(vault), sealedIdentity = Files.readAllBytes(identity);
        var mismatch = console(List.of(PASSWORD, "password", PASSWORD, CHANGED, "different-test-password", "quit"));
        assertTrue(mismatch.output().contains("Passwords do not match"), mismatch.output());
        assertArrayEquals(before, Files.readAllBytes(vault));
        var wrong = console(List.of(PASSWORD, "password", "wrong-test-password", CHANGED, CHANGED, "quit"));
        assertTrue(wrong.output().contains("Master password change refused"), wrong.output());
        assertArrayEquals(before, Files.readAllBytes(vault));
        try (var receiver = new LoopbackNode(root, "peer")) {
            String message;
            try (var sender = profileNode()) {
                sender.connect(receiver);
                message = deliver(sender, receiver, "password history before rewrap");
                assertEquals("password history before rewrap", sender.message(receiver, message).text());
            }
            var changed = console(List.of(PASSWORD, "password", PASSWORD, CHANGED, CHANGED, "quit"));
            assertTrue(changed.output().contains("Master password changed."), changed.output());
            assertFalse(Arrays.equals(before, Files.readAllBytes(vault)));
            assertArrayEquals(sealedIdentity, Files.readAllBytes(identity));
            var rejected = console(List.of(PASSWORD));
            assertNotEquals(0, rejected.exit(), rejected.output());
            assertTrue(rejected.output().contains("Incorrect password or damaged vault"), rejected.output());
            var reopened = console(List.of(CHANGED, "quit"));
            assertEquals(0, reopened.exit(), reopened.output());
            for (var attempt : List.of(initialized, mismatch, wrong, changed, rejected, reopened)) {
                assertFalse(attempt.output().contains(PASSWORD));
                assertFalse(attempt.output().contains(CHANGED));
            }
            try (var sender = profileNode(CHANGED)) {
                assertEquals("password history before rewrap", sender.message(receiver, message).text());
                sender.connect(receiver);
                deliver(sender, receiver, "password followup after rewrap");
            }
        }
    }

    @Test
    @Tag("backup-cli")
    void backupCommandsAndRestoreFlagsPreserveIdentityAndNeverOverwriteRecoveryKey() throws Exception {
        var initialized = console(List.of(PASSWORD, PASSWORD, "quit"));
        assertEquals(0, initialized.exit(), initialized.output());
        Path archive = root.resolve("manual backup.sencentrabackup");
        Path key = root.resolve("private recovery.key");
        try (var peer = new LoopbackNode(root, "peer")) {
            String id, message;
            try (var sender = profileNode()) {
                id = sender.id();
                sender.connect(peer);
                sender.node().getContactService().addContact(peer.id(), "backup-contact");
                message = deliver(sender, peer, "backed up message");
            }
            var backup = console(List.of(PASSWORD, "backup-key " + key, "backup-auto-key " + key,
                    "backup-categories contacts,settings,profile,directory,history", "backup " + archive,
                    "backup-status", "quit"));
            assertEquals(0, backup.exit(), backup.output());
            assertTrue(backup.output().contains("Backup created:"), backup.output());
            assertTrue(backup.output().contains("Recovery key: CONFIGURED"), backup.output());
            byte[] before = Files.readAllBytes(key);
            assertEquals(32, before.length);
            if (Files.getFileStore(key).supportsFileAttributeView("posix"))
                assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                        Files.getPosixFilePermissions(key));
            var overwrite = console(List.of(PASSWORD, "backup-key " + key, "quit"));
            assertTrue(overwrite.output().contains("Error:"), overwrite.output());
            assertArrayEquals(before, Files.readAllBytes(key));
            try (var lock = ProfileAccess.open(profile())) {
                assertTrue(lock.exists());
                var locked = run(PASSWORD + "\n", "--restore", archive.toString(), "--replace");
                assertNotEquals(0, locked.exit(), locked.output());
                assertTrue(locked.output().contains("already in use"), locked.output());
            }
            var noReplace = run(PASSWORD + "\n", "--restore", archive.toString());
            assertNotEquals(0, noReplace.exit(), noReplace.output());
            var wrong = run("wrong-password\n", "--restore", archive.toString(), "--replace");
            assertNotEquals(0, wrong.exit(), wrong.output());
            try (var sender = profileNode()) {
                assertEquals("backed up message", sender.message(peer, message).text());
            }
            var recovered = run(CHANGED + "\n" + CHANGED + "\n", "--restore", archive.toString(), "--replace",
                    "--recovery-key", key.toString());
            assertEquals(0, recovered.exit(), recovered.output());
            assertTrue(recovered.output().contains("Profile restored. Node ID: " + id));
            assertFalse(recovered.output().contains("Sencentra is running."));
            assertTrue(Files.isDirectory(profile().resolveSibling(".sencentra.restore-previous")));
            try (var sender = profileNode(CHANGED)) {
                assertEquals(id, sender.id());
                assertEquals("backed up message", sender.message(peer, message).text());
                assertEquals(1, sender.count("SELECT COUNT(*) FROM contacts WHERE node_id=?", peer.id()));
                assertEquals(0, sender.count("SELECT COUNT(*) FROM settings WHERE setting_key LIKE 'backup_%'"));
                deliver(sender, peer, "restored identity can send");
            }
            for (var attempt : List.of(backup, overwrite, recovered)) {
                assertFalse(attempt.output().contains(PASSWORD));
                assertFalse(attempt.output().contains(CHANGED));
            }
        }
    }

    private LoopbackNode profileNode() throws Exception {
        return profileNode(PASSWORD);
    }

    private LoopbackNode profileNode(String password) throws Exception {
        Path directory = profile();
        return new LoopbackNode(directory.getParent(), directory.getFileName().toString(), HOST, password);
    }

    private Path profile() {
        String platform = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        return (platform.contains("mac") ? root.resolve("Library/Application Support") : root.resolve("data"))
                .resolve("sencentra");
    }

    private Result console(List<String> lines) throws Exception {
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            port = socket.getLocalPort();
        }
        return run(String.join("\n", lines) + "\n", "--bind", HOST, "--host", HOST, "--port", Integer.toString(port));
    }

    private Result run(String input, String... arguments) throws Exception {
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        String jar = System.getProperty("sencentra.test.jar");
        assertTrue(jar != null && Files.isRegularFile(Path.of(jar)), "Failsafe requires the packaged application");
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "--enable-native-access=ALL-UNNAMED", "--illegal-native-access=deny", "-jar", jar, "--cli"));
        command.addAll(List.of(arguments));
        Path log = Files.createTempFile(root, "console-", ".log");
        var builder = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile());
        for (String variable : List.of("JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS"))
            builder.environment().remove(variable);
        builder.environment().put("JDK_JAVA_OPTIONS",
                "\"-Duser.home=" + root + "\" \"-Djava.io.tmpdir=" + root + "\" --illegal-native-access=deny");
        builder.environment().put("XDG_DATA_HOME", root.resolve("data").toString());
        builder.environment().put("XDG_CONFIG_HOME", root.resolve("config").toString());
        builder.environment().put("LOCALAPPDATA", root.resolve("data").toString());
        builder.environment().put("APPDATA", root.resolve("config").toString());
        Process process = builder.start();
        try {
            try (var stdin = process.getOutputStream()) {
                stdin.write(input.getBytes(StandardCharsets.UTF_8));
            }
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), "CLI did not exit");
            return new Result(process.exitValue(), Files.readString(log));
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(child -> Objects.requireNonNull(child).destroyForcibly());
                process.destroyForcibly();
                if (!process.waitFor(5, TimeUnit.SECONDS))
                    throw new IOException("Unable to stop CLI test process");
            }
        }
    }

    private record Result(int exit, String output) {
    }
}
