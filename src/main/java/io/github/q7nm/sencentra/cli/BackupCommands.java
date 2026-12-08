package io.github.q7nm.sencentra.cli;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.backup.BackupPolicy;
import io.github.q7nm.sencentra.backup.BackupRecoveryKeyFile;
import io.github.q7nm.sencentra.backup.BackupSelection;

final class BackupCommands {

    private final NodeRuntime runtime;

    BackupCommands(NodeRuntime runtime) {
        this.runtime = runtime;
    }

    void createBackup(String line) throws Exception {
        var service = runtime.getBackupService();
        var result = service
                .createManual(Path.of(CommandText.commandTail(line)), service.policy().selection(), true, null)
                .toCompletableFuture().get();
        System.out.println("Backup created: " + result);
    }

    void generateBackupKey(String line) throws Exception {
        BackupRecoveryKeyFile.generate(Path.of(CommandText.commandTail(line)));
        System.out.println("Recovery key file created. Keep it private and separate from your archives.");
    }

    void configureBackupKey(String line) throws Exception {
        String path = CommandText.commandTail(line);
        var service = runtime.getBackupService();
        var old = service.policy();
        byte[] key = "-".equals(path) ? null : BackupRecoveryKeyFile.read(Path.of(path));
        try {
            service.configureAsync(new BackupPolicy(old.enabled(), old.directory(), old.intervalHours(),
                    old.retention(), old.selection(), key != null), key).toCompletableFuture().get();
            System.out.println("Backup recovery key " + (key == null ? "disabled" : "configured") + ".");
        } finally {
            if (key != null)
                Arrays.fill(key, (byte) 0);
        }
    }

    void configureAutomaticBackup(String line) throws Exception {
        String tail = CommandText.commandTail(line);
        var service = runtime.getBackupService();
        var old = service.policy();
        BackupPolicy next;
        if ("off".equalsIgnoreCase(tail)) {
            next = new BackupPolicy(false, old.directory(), old.intervalHours(), old.retention(), old.selection(),
                    old.recoveryEnabled());
        } else {
            String[] args = tail.split("\\s+", 3);
            if (args.length != 3)
                throw new IllegalArgumentException("Usage: backup-auto <hours> <versions> <directory> | off");
            next = new BackupPolicy(true, Path.of(args[2]), Integer.parseInt(args[0]), Integer.parseInt(args[1]),
                    old.selection(), old.recoveryEnabled());
        }
        service.configureAsync(next, null).toCompletableFuture().get();
        System.out.println("Automatic backup " + (next.enabled() ? "enabled" : "disabled") + ".");
    }

    void configureBackupCategories(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException(
                    "Usage: backup-categories <default|none|contacts,settings,profile,directory,history,attachments>");
        BackupSelection selected;
        if ("default".equals(parts[1]))
            selected = BackupSelection.defaults();
        else if ("none".equals(parts[1]))
            selected = new BackupSelection(false, false, false, false, false, false);
        else {
            var allowed = Set.of("contacts", "settings", "profile", "directory", "history", "attachments");
            var chosen = new HashSet<>(Arrays.asList(parts[1].split(",", -1)));
            if (!allowed.containsAll(chosen))
                throw new IllegalArgumentException("Unknown backup category");
            selected = new BackupSelection(chosen.contains("contacts"), chosen.contains("settings"),
                    chosen.contains("profile"), chosen.contains("directory"), chosen.contains("history"),
                    chosen.contains("attachments"));
        }
        var service = runtime.getBackupService();
        var old = service.policy();
        service.configureAsync(new BackupPolicy(old.enabled(), old.directory(), old.intervalHours(), old.retention(),
                selected, old.recoveryEnabled()), null).toCompletableFuture().get();
        System.out.println("Backup categories configured.");
    }

    void showBackupStatus(String[] parts) {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: backup-status");
        var service = runtime.getBackupService();
        var policy = service.policy();
        var status = service.status();
        System.out.println("Automatic backup: " + (policy.enabled() ? "ENABLED" : "DISABLED"));
        System.out.println("Directory: " + (policy.directory() == null ? "not configured" : policy.directory()));
        System.out.println("Interval: " + policy.intervalHours() + " h; versions: " + policy.retention());
        System.out.println("Categories: " + policy.selection());
        System.out.println("Recovery key: " + (policy.recoveryEnabled() ? "CONFIGURED" : "DISABLED"));
        System.out.println("Last automatic backup: "
                + (status.lastSuccessMillis() == 0 ? "never" : Instant.ofEpochMilli(status.lastSuccessMillis())));
        System.out.println("Automatic backup error: " + status.error());
        System.out.println("Backup operation running: " + (status.running() || service.operationPending()));
    }
}
