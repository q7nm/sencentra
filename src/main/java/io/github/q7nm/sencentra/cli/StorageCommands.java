package io.github.q7nm.sencentra.cli;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import io.github.q7nm.sencentra.app.NodeRuntime;

final class StorageCommands {

    private final NodeRuntime runtime;
    private final BufferedReader input;

    StorageCommands(NodeRuntime runtime, BufferedReader input) {
        this.runtime = runtime;
        this.input = input;
    }

    private boolean confirmStorage(String action) throws IOException {
        System.out.print(tr("Type ") + action + tr(" to confirm: "));
        System.out.flush();
        var terminal = PasswordInput.terminal();
        return action.equals(terminal == null ? input.readLine() : terminal.readLine());
    }

    void showStorage(String[] parts) throws Exception {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: storage");
        var s = runtime.getFileOperations().storageReport().toCompletableFuture().get();
        System.out.println(tr("Storage report (bytes)"));
        System.out.printf(Locale.ROOT,
                tr("Database=%d sidecars=%d other profile files=%d free disk=%d reusable database pages=%d%n"),
                s.databaseBytes(), s.sidecarBytes(), s.profileOtherBytes(), s.freeDiskBytes(),
                s.reusableDatabaseBytes());
        System.out.printf(Locale.ROOT, tr("History payload=%d local files=%d reserved=%d quota=%d transfers=%d%n"),
                s.historyPayloadBytes(), s.localStoredBytes(), s.localReservedBytes(), s.localQuotaBytes(),
                s.localTransfers());
        System.out.printf(Locale.ROOT, tr("Relay messages=%d files=%d reserved=%d reservations=%d%n"),
                s.relayMessageBytes(), s.relayFileBytes(), s.relayReservedBytes(), s.relayReservations());
        var b = s.automaticBackups();
        System.out.println(b.available() ? tr("Automatic backups: ") + b.files() + tr(" files, ") + b.bytes() + tr(" bytes")
                : tr("Automatic backup directory unavailable"));
        System.out.println(tr("Payload categories are inside the database; do not add them to its physical size."));
    }

    void manageLocalStorage(String[] parts) throws Exception {
        if (parts.length > 2)
            throw new IllegalArgumentException("Usage: storage-local-limit [MiB] or storage-retention [days]");
        var files = runtime.getFileOperations();
        var p = files.policyAsync().toCompletableFuture().get();
        if (parts.length == 2) {
            long value = Long.parseLong(parts[1]);
            boolean quota = parts[0].equals("storage-local-limit");
            if (value < 0 || value > (quota ? 1048576 : 365))
                throw new IllegalArgumentException("Invalid local storage value");
            if (!quota && value > 0) {
                System.out.println(
                        tr("Automatic cleanup may remove old unexported local file copies; active transfers are retained."));
                if (!confirmStorage("ENABLE")) {
                    System.out.println(tr("Storage change cancelled."));
                    return;
                }
            }
            p = files.setLocalStorage(quota ? value * 1048576 : -1, quota ? -1 : value * 86400000).completion()
                    .toCompletableFuture().get();
        }
        System.out.println(tr("Local storage: quota=") + p.quotaBytes() / 1048576 + tr(" MiB retention=")
                + p.retentionMillis() / 86400000 + tr(" days (0 = off)"));
    }

    void cleanStorage(String[] parts) throws Exception {
        if (parts.length != 3 || !parts[1].matches("exported|all"))
            throw new IllegalArgumentException("Usage: storage-clean <exported|all> <minimumAgeDays>");
        long days = Long.parseLong(parts[2]);
        if (days < 0 || days > 36500)
            throw new IllegalArgumentException("Invalid minimum age");
        boolean all = parts[1].equals("all");
        System.out.println(all ? tr("Warning: unexported delivered attachments may be permanently lost.")
                : tr("Only delivered attachments previously exported are selected."));
        if (!confirmStorage("CLEAN")) {
            System.out.println(tr("Storage cleanup cancelled."));
            return;
        }
        long cutoff = Math.max(0, System.currentTimeMillis() - days * 86400000L);
        var result = runtime.getFileOperations().cleanStorage(cutoff, all, true).completion().toCompletableFuture()
                .get();
        System.out.println(
                tr("Local copies removed: ") + result.transfers() + tr(", released logical bytes: ") + result.releasedBytes());
    }

    void optimizeStorage(String[] parts) throws Exception {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: storage-optimize");
        System.out.println(
                tr("SQLite VACUUM may temporarily block other database work and require additional free disk space."));
        if (!confirmStorage("OPTIMIZE")) {
            System.out.println(tr("Storage optimization cancelled."));
            return;
        }
        var result = runtime.getFileOperations().optimizeStorage(true).completion().toCompletableFuture().get();
        System.out.println(tr("Database optimized: ") + result.beforeBytes() + " -> " + result.afterBytes() + tr(" bytes."));
    }

    void manageStorageLimit(String[] parts) throws Exception {
        if (parts.length != 1 && parts.length != 3) {
            throw new IllegalArgumentException("Usage: storage-limit [totalMiB fileMiB]");
        }
        if (parts.length == 3) {
            long total = Long.parseLong(parts[1]);
            long files = Long.parseLong(parts[2]);
            if (total < 0 || total > 1_048_576 || files < 0 || files > total) {
                throw new IllegalArgumentException("Invalid storage limits");
            }
            runtime.setRelayStorageLimits(total * 1024 * 1024, files * 1024 * 1024);
        }
        var capacity = runtime.getRelayStorageCapacity();
        System.out.printf(Locale.ROOT, tr("Relay storage: quota=%d MiB, file quota=%d MiB, allocated=%d bytes%n"),
                capacity.quota() / 1048576, capacity.fileQuota() / 1048576, capacity.allocated());
        System.out.printf(Locale.ROOT, tr("Available=%d bytes, files=%d bytes, slots=%d%n"), capacity.available(),
                capacity.fileAvailable(), capacity.availableSlots());
        System.out.println(
                tr("Offline text and accepted file placement, retrieval and signed delivery receipts are enabled."));
    }

    void queryStoragePeer(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: storage-peer <nodeId>");
        var capacity = runtime.queryRelayStorage(parts[1]).get(6, TimeUnit.SECONDS);
        System.out.printf(Locale.ROOT, tr("Peer capacity: %d bytes, files=%d bytes, slots=%d, retention=%d h%n"),
                capacity.availableBytes(), capacity.availableFileBytes(), capacity.availableSlots(),
                capacity.maxRetentionMillis() / 3600000);
        System.out.println(tr("Signed snapshot, not a reservation."));
    }
}
