package io.github.q7nm.sencentra.backup;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.identity.IdentityManager;
import io.github.q7nm.sencentra.identity.IdentityStorage;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

@Tag("component")
@Tag("backup-schedule")
@Timeout(180)
final class BackupScheduleTest {

    @Test
    void schedulesAndRotatesOnlyManagedBackups(@TempDir Path root) throws Exception {
        Path profile = root.resolve("profile"), output = Files.createDirectory(root.resolve("copies"));
        Path identityFile = profile.resolve("keys/identity.bin");
        char[] password = "schedule-password".toCharArray(), changed = "recovered-password".toCharArray();
        byte[] recovery = BackupArchive.generateRecoveryKey();
        var now = new AtomicLong(1000000000L);
        try (var vault = new VaultManager(profile.resolve("keys/vault.bin"))) {
            vault.create(password);
            var identity = new IdentityManager(new IdentityStorage(vault, identityFile)).createIdentity();
            String id = identity.nodeId();
            var db = new DatabaseManager(profile.resolve("sencentra.db"));
            db.initialize();
            Path automatic = output.resolve("sencentra-auto-" + id);
            Path first;
            try (var service = new BackupService(db, identityFile, profile, id, vault, now::get)) {
                assertTrue(!service.policy().enabled() && service.policy().retention() == 5
                        && service.policy().intervalHours() == 24, "Invalid defaults");
                service.runDue();
                assertTrue(!Files.exists(automatic), "Disabled backup ran");
                try {
                    service.configure(new BackupPolicy(true, profile, 24, 2, BackupSelection.defaults(), false), null);
                    throw new AssertionError("Profile backup destination accepted");
                } catch (IOException expected) {
                }
                service.configure(new BackupPolicy(true, output, 24, 2, BackupSelection.defaults(), true), recovery);
                service.runDue();
                assertTrue(service.status().error() == BackupService.Error.NONE
                        && service.status().lastSuccessMillis() == now.get(), "First backup failed");
                first = archives(automatic).getFirst();
                service.runDue();
                assertTrue(archives(automatic).size() == 1, "Repeated backup before due time");
                String stored = new SettingsStorage(db).findSetting("backup_policy").orElseThrow();
                assertTrue(
                        !stored.contains(Base64.getUrlEncoder().withoutPadding().encodeToString(recovery))
                                && !stored.contains(HexFormat.of().formatHex(recovery)),
                        "Plain recovery key persisted");
            }
            try (var service = new BackupService(db, identityFile, profile, id, vault, now::get)) {
                assertTrue(service.policy().enabled() && service.policy().recoveryEnabled(), "Policy not persisted");
                service.runDue();
                assertTrue(archives(automatic).size() == 1, "Restart ignored last success");
                Path manual = Files.writeString(automatic.resolve("manual.sencentrabackup"), "manual");
                Path fake = Files.writeString(automatic.resolve(
                        "auto-0000000000000000000-" + "0".repeat(32) + "-" + "0".repeat(32) + ".sencentrabackup"),
                        "foreign");
                now.addAndGet(TimeUnit.HOURS.toMillis(24));
                service.runDue();
                assertTrue(archives(automatic).size() == 2, "Second backup missing");
                long measured = 0;
                for (Path copy : archives(automatic))
                    measured += Files.size(copy);
                assertTrue(service.usage().available() && service.usage().files() == 2
                        && service.usage().bytes() == measured, "Backup usage included foreign files");
                now.addAndGet(TimeUnit.HOURS.toMillis(24));
                Path moved = root.resolve("copies-moved");
                Files.move(output, moved);
                Files.writeString(output, "not a directory");
                assertTrue(!service.usage().available(), "Detached backup directory reported available");
                service.runDue();
                assertTrue(service.status().error() == BackupService.Error.COPY_FAILED, "Failure not reported");
                assertTrue(archives(moved.resolve(automatic.getFileName())).size() == 2, "Failure deleted old copies");
                Files.delete(output);
                Files.move(moved, output);
                service.runDue();
                assertTrue(archives(automatic).size() == 2 && Files.exists(first), "Retry ignored backoff");
                now.addAndGet(TimeUnit.MINUTES.toMillis(5));
                service.runDue();
                assertTrue(service.status().error() == BackupService.Error.NONE, "Retry failed");
                assertTrue(archives(automatic).size() == 2 && !Files.exists(first), "Rotation failed");
                assertTrue(Files.readString(manual).equals("manual") && Files.readString(fake).equals("foreign"),
                        "Unowned file deleted");
                Path latest = archives(automatic).getLast();
                Path restored = root.resolve("restored");
                var result = BackupRestore.restoreWithRecovery(latest, restored, recovery, changed, false);
                assertTrue(result.nodeId().equals(id), "Recovery identity mismatch");
                var restoredSettings = new SettingsStorage(new DatabaseManager(restored.resolve("sencentra.db")));
                assertTrue(restoredSettings.findSetting("backup_policy").isEmpty()
                        && restoredSettings.findSetting("backup_status").isEmpty(), "Scheduler state restored");
                service.configure(new BackupPolicy(false, output, 24, 2, BackupSelection.defaults(), true), null);
                now.addAndGet(TimeUnit.HOURS.toMillis(48));
                service.runDue();
                assertTrue(archives(automatic).size() == 2 && Files.exists(latest),
                        "Disabled service changed archives");
            }
        } finally {
            Arrays.fill(password, '\0');
            Arrays.fill(changed, '\0');
            Arrays.fill(recovery, (byte) 0);
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(p);
            }
        }
    }

    private static List<Path> archives(Path directory) throws Exception {
        try (var paths = Files.list(directory)) {
            return paths.filter(p -> p.getFileName().toString().startsWith("auto-")
                    && !p.getFileName().toString().startsWith("auto-0000000000000000000-")).sorted().toList();
        }
    }
}
