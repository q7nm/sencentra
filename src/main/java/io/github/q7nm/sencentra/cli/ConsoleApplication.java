package io.github.q7nm.sencentra.cli;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.AppEvent;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.network.discovery.NetworkAddresses;
import io.github.q7nm.sencentra.peer.PeerInfo;
import io.github.q7nm.sencentra.peer.DirectoryEntry;
import io.github.q7nm.sencentra.messaging.model.ReceivedMessage;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.routing.Route;

import io.github.q7nm.sencentra.backup.BackupPolicy;
import io.github.q7nm.sencentra.backup.BackupSelection;
import io.github.q7nm.sencentra.backup.BackupRecoveryKeyFile;
import java.nio.file.Path;
import java.io.BufferedReader;
import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Arrays;
import java.util.Locale;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

public final class ConsoleApplication implements AutoCloseable {

    private final NodeRuntime runtime;
    private final BufferedReader input;
    private final Runnable unsubscribe;
    private List<DirectoryEntry> lastDiscoveredPage = List.of();
    private String historySearchPeer, historySearchQuery;
    private io.github.q7nm.sencentra.messaging.model.HistorySearchPage.Cursor historySearchCursor;

    public ConsoleApplication(NodeRuntime runtime, BufferedReader input) {
        if (runtime == null || input == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }

        this.runtime = runtime;
        this.input = input;
        this.unsubscribe = runtime.subscribe(this::handleEvent);
    }

    private void handleEvent(AppEvent event) {
        if (event instanceof AppEvent.MessageReceived received) {
            printIncomingMessage(received.message());
        } else if (event instanceof AppEvent.MessageDelivered delivered) {
            printDeliveryConfirmation(delivered.messageId());
        }
    }

    @Override
    public void close() {
        unsubscribe.run();
    }

    public void run() throws IOException {
        while (true) {
            printPrompt();

            java.io.Console console = PasswordInput.terminal();
            String line = console == null ? input.readLine() : console.readLine();

            if (line == null || !execute(line)) {
                break;
            }
        }

        System.out.println(ConsoleColors.gray("Stopping Sencentra..."));
    }

    private boolean execute(String line) {
        if (line == null || line.isBlank()) {
            return true;
        }

        String[] parts = line.trim().split("\\s+", 3);
        String command = parts[0].toLowerCase(Locale.ROOT);

        try {
            switch (command) {
                case "help" -> printHelp();
                case "status" -> printStatus();
                case "password" -> changePassword(parts);
                case "backup" -> createBackup(line);
                case "backup-key" -> generateBackupKey(line);
                case "backup-auto-key" -> configureBackupKey(line);
                case "backup-auto" -> configureAutomaticBackup(line);
                case "backup-categories" -> configureBackupCategories(parts);
                case "backup-status" -> showBackupStatus(parts);
                case "stats" -> printStatistics();
                case "peers" -> printPeers();
                case "neighbors" -> printNeighbors();
                case "lan" -> manageLan(parts);
                case "contacts" -> printDirectory(parts, true);
                case "search" -> printDirectory(parts, false);
                case "search-page" -> searchDirectoryPage(parts);
                case "add-selected" -> addSelected(parts);
                case "add" -> addContact(parts);
                case "remove" -> removeContact(parts);
                case "address" -> setContactAddress(parts);
                case "rename" -> renamePeer(parts);
                case "profile-description" -> editProfileDescription(line);
                case "profile-status" -> editProfileStatus(line);
                case "profile-avatar" -> editProfileAvatar(line);
                case "profile-details" -> showProfileDetails(parts);
                case "profile-cached" -> showCachedProfile(parts);
                case "profile-visibility" -> editProfileVisibility(parts);
                case "profile-fetch" -> fetchProfile(parts);
                case "profile" -> manageProfile(parts);
                case "relay-limit" -> manageRelayLimit(parts);
                case "relay-rate", "relay-send-rate" -> manageFileRate(parts);
                case "text-relay", "traffic-limit", "relay-scope" -> manageTextRelay(parts);
                case "relay-avoid", "relay-allow", "relay-avoided" -> manageAvoidedRelays(parts);
                case "storage-limit" -> manageStorageLimit(parts);
                case "storage" -> showStorage(parts);
                case "storage-local-limit", "storage-retention" -> manageLocalStorage(parts);
                case "storage-clean" -> cleanStorage(parts);
                case "storage-optimize" -> optimizeStorage(parts);
                case "storage-peer" -> queryStoragePeer(parts);
                case "routes" -> printRoutes();
                case "connect" -> connect(parts);
                case "disconnect" -> disconnect(parts);
                case "discover" -> discover(parts);
                case "file-route" -> findFileRoute(parts);
                case "probe" -> probe(parts);
                case "session" -> establishSession(parts);
                case "send" -> sendMessage(parts);
                case "retry", "forward", "file-forward", "file-retry" -> copyMessage(parts);
                case "reply" -> replyMessage(parts);
                case "edit" -> editMessage(parts);
                case "delete" -> deleteMessage(parts);
                case "file-offer" -> offerFile(parts);
                case "image-offer" -> offerImage(parts);
                case "file-reply" -> offerFileReply(parts);
                case "file-offers" -> listFileOffers(parts);
                case "file-accept" -> decideFile(parts, true);
                case "file-reject" -> decideFile(parts, false);
                case "file-pause" ->
                    fileLifecycle(parts, io.github.q7nm.sencentra.protocol.payload.files.FileControl.Type.PAUSE);
                case "file-resume" ->
                    fileLifecycle(parts, io.github.q7nm.sencentra.protocol.payload.files.FileControl.Type.RESUME);
                case "file-cancel" ->
                    fileLifecycle(parts, io.github.q7nm.sencentra.protocol.payload.files.FileControl.Type.CANCEL);
                case "file-progress" -> fileProgress(parts);
                case "file-save" -> saveFile(parts);
                case "file-remove" -> removeFile(parts);
                case "typing" -> typing(parts);
                case "typing-status" -> typingStatus(parts);
                case "history" -> showHistory(parts);
                case "history-search" -> searchHistory(parts);
                case "history-export" -> exportHistory(line);
                case "notifications" -> manageNotifications(parts);
                case "privacy" -> managePrivacy(parts);
                case "block" -> blockPeer(parts, true);
                case "unblock" -> blockPeer(parts, false);
                case "blocked" -> printBlocked(parts);
                case "mute" -> muteNotifications(parts, true);
                case "unmute" -> muteNotifications(parts, false);
                case "history-search-next" -> nextHistorySearch(parts);
                case "chats" -> showChats(parts, false);
                case "archived" -> showChats(parts, true);
                case "pin", "unpin", "archive", "unarchive" -> changeConversationState(parts);
                case "history-clear" -> clearHistory(parts);
                case "read" -> markRead(parts);
                case "quit", "exit" -> {
                    return false;
                }
                default -> System.out.println(
                        ConsoleColors.red("Unknown command.")
                                + " Type " + ConsoleColors.yellow("help") + ".");
            }
        } catch (Exception exception) {
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }

            System.out.println(ConsoleColors.red("Error: ")
                    + rootMessage(exception));
        }

        return true;
    }

    private void changePassword(String[] parts) throws Exception {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: password (interactive prompts only)");
        char[] current = null, next = null, confirmation = null;
        try {
            current = PasswordInput.read(input, "Current master password: ");
            next = PasswordInput.read(input, "New master password: ");
            confirmation = PasswordInput.read(input, "Repeat new master password: ");
            if (!Arrays.equals(next, confirmation))
                throw new IllegalArgumentException("Passwords do not match");
            try {
                runtime.changeMasterPassword(current, next);
            } catch (java.security.GeneralSecurityException exception) {
                System.out.println(ConsoleColors
                        .red("Master password change refused: incorrect current password or damaged vault."));
                return;
            }
            System.out.println("Master password changed.");
        } finally {
            if (current != null)
                Arrays.fill(current, '\0');
            if (next != null)
                Arrays.fill(next, '\0');
            if (confirmation != null)
                Arrays.fill(confirmation, '\0');
        }
    }

    private static String commandTail(String line) {
        String[] parts = line.trim().split("\\s+", 2);
        if (parts.length != 2 || parts[1].isBlank())
            throw new IllegalArgumentException("Missing command argument");
        return parts[1];
    }

    private void createBackup(String line) throws Exception {
        var service = runtime.getBackupService();
        var result = service.createManual(Path.of(commandTail(line)), service.policy().selection(), true, null)
                .toCompletableFuture().get();
        System.out.println("Backup created: " + result);
    }

    private void generateBackupKey(String line) throws Exception {
        BackupRecoveryKeyFile.generate(Path.of(commandTail(line)));
        System.out.println("Recovery key file created. Keep it private and separate from your archives.");
    }

    private void configureBackupKey(String line) throws Exception {
        String path = commandTail(line);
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

    private void configureAutomaticBackup(String line) throws Exception {
        String tail = commandTail(line);
        var service = runtime.getBackupService();
        var old = service.policy();
        BackupPolicy next;
        if ("off".equalsIgnoreCase(tail)) {
            next = new BackupPolicy(false, old.directory(), old.intervalHours(), old.retention(),
                    old.selection(), old.recoveryEnabled());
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

    private void configureBackupCategories(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException(
                    "Usage: backup-categories <default|none|contacts,settings,profile,directory,history,attachments>");
        BackupSelection selected;
        if ("default".equals(parts[1]))
            selected = BackupSelection.defaults();
        else if ("none".equals(parts[1]))
            selected = new BackupSelection(false, false, false, false, false, false);
        else {
            var allowed = java.util.Set.of("contacts", "settings", "profile", "directory", "history", "attachments");
            var chosen = new java.util.HashSet<>(Arrays.asList(parts[1].split(",", -1)));
            if (!allowed.containsAll(chosen))
                throw new IllegalArgumentException("Unknown backup category");
            selected = new BackupSelection(chosen.contains("contacts"), chosen.contains("settings"),
                    chosen.contains("profile"), chosen.contains("directory"), chosen.contains("history"),
                    chosen.contains("attachments"));
        }
        var service = runtime.getBackupService();
        var old = service.policy();
        service.configureAsync(new BackupPolicy(old.enabled(), old.directory(), old.intervalHours(),
                old.retention(), selected, old.recoveryEnabled()), null).toCompletableFuture().get();
        System.out.println("Backup categories configured.");
    }

    private void showBackupStatus(String[] parts) {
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

    private void manageLan(String[] parts) throws Exception {
        if (parts.length > 2)
            throw new IllegalArgumentException("Usage: lan [on|off]");
        if (parts.length == 2) {
            switch (parts[1].toLowerCase(Locale.ROOT)) {
                case "on" -> runtime.setLanDiscoveryEnabled(true);
                case "off" -> runtime.setLanDiscoveryEnabled(false);
                default -> throw new IllegalArgumentException("Usage: lan [on|off]");
            }
        }

        System.out.println("LAN discovery: " + (runtime.isLanDiscoveryRunning() ? "RUNNING"
                : runtime.isLanDiscoveryEnabled() ? "UNAVAILABLE" : "DISABLED"));
        System.out.println("UDP multicast port: " + NetworkLimits.DEFAULT_PORT);
        var peers = runtime.getLanPeers();
        for (var peer : peers) {
            String state = runtime.isConnected(peer.nodeId()) ? "CONNECTED" : "ANNOUNCED";
            System.out.println(state + "  " + peer.nodeId() + "  "
                    + NetworkAddresses.endpoint(peer.host(), peer.port()));
        }
        if (peers.isEmpty())
            System.out.println(ConsoleColors.gray("No current LAN announcements."));
    }

    private boolean confirmStorage(String action) throws IOException {
        System.out.print("Type " + action + " to confirm: ");
        System.out.flush();
        var terminal = PasswordInput.terminal();
        return action.equals(terminal == null ? input.readLine() : terminal.readLine());
    }

    private void showStorage(String[] parts) throws Exception {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: storage");
        var s = runtime.getFileOperations().storageReport().toCompletableFuture().get();
        System.out.println("Storage report (bytes)");
        System.out.printf(Locale.ROOT,
                "Database=%d sidecars=%d other profile files=%d free disk=%d reusable database pages=%d%n",
                s.databaseBytes(), s.sidecarBytes(), s.profileOtherBytes(), s.freeDiskBytes(),
                s.reusableDatabaseBytes());
        System.out.printf(Locale.ROOT, "History payload=%d local files=%d reserved=%d quota=%d transfers=%d%n",
                s.historyPayloadBytes(), s.localStoredBytes(), s.localReservedBytes(), s.localQuotaBytes(),
                s.localTransfers());
        System.out.printf(Locale.ROOT, "Relay messages=%d files=%d reserved=%d reservations=%d%n",
                s.relayMessageBytes(), s.relayFileBytes(), s.relayReservedBytes(), s.relayReservations());
        var b = s.automaticBackups();
        System.out.println(b.available() ? "Automatic backups: " + b.files() + " files, " + b.bytes() + " bytes"
                : "Automatic backup directory unavailable");
        System.out.println("Payload categories are inside the database; do not add them to its physical size.");
    }

    private void manageLocalStorage(String[] parts) throws Exception {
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
                        "Automatic cleanup may remove old unexported local file copies; active transfers are retained.");
                if (!confirmStorage("ENABLE")) {
                    System.out.println("Storage change cancelled.");
                    return;
                }
            }
            p = files.setLocalStorage(quota ? value * 1048576 : -1, quota ? -1 : value * 86400000)
                    .completion().toCompletableFuture().get();
        }
        System.out.println("Local storage: quota=" + p.quotaBytes() / 1048576 + " MiB retention="
                + p.retentionMillis() / 86400000 + " days (0 = off)");
    }

    private void cleanStorage(String[] parts) throws Exception {
        if (parts.length != 3 || !parts[1].matches("exported|all"))
            throw new IllegalArgumentException("Usage: storage-clean <exported|all> <minimumAgeDays>");
        long days = Long.parseLong(parts[2]);
        if (days < 0 || days > 36500)
            throw new IllegalArgumentException("Invalid minimum age");
        boolean all = parts[1].equals("all");
        System.out.println(all ? "Warning: unexported delivered attachments may be permanently lost."
                : "Only delivered attachments previously exported are selected.");
        if (!confirmStorage("CLEAN")) {
            System.out.println("Storage cleanup cancelled.");
            return;
        }
        long cutoff = Math.max(0, System.currentTimeMillis() - days * 86400000L);
        var result = runtime.getFileOperations().cleanStorage(cutoff, all, true).completion().toCompletableFuture()
                .get();
        System.out.println(
                "Local copies removed: " + result.transfers() + ", released logical bytes: " + result.releasedBytes());
    }

    private void optimizeStorage(String[] parts) throws Exception {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: storage-optimize");
        System.out.println(
                "SQLite VACUUM may temporarily block other database work and require additional free disk space.");
        if (!confirmStorage("OPTIMIZE")) {
            System.out.println("Storage optimization cancelled.");
            return;
        }
        var result = runtime.getFileOperations().optimizeStorage(true).completion().toCompletableFuture().get();
        System.out.println("Database optimized: " + result.beforeBytes() + " -> " + result.afterBytes() + " bytes.");
    }

    private void manageStorageLimit(String[] parts) throws Exception {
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
        System.out.printf(Locale.ROOT,
                "Relay storage: quota=%d MiB, file quota=%d MiB, allocated=%d bytes%n",
                capacity.quota() / 1048576, capacity.fileQuota() / 1048576, capacity.allocated());
        System.out.printf(Locale.ROOT, "Available=%d bytes, files=%d bytes, slots=%d%n",
                capacity.available(), capacity.fileAvailable(), capacity.availableSlots());
        System.out.println(
                "Offline text and accepted file placement, retrieval and signed delivery receipts are enabled.");
    }

    private void queryStoragePeer(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: storage-peer <nodeId>");
        var capacity = runtime.queryRelayStorage(parts[1]).get(6, TimeUnit.SECONDS);
        System.out.printf(Locale.ROOT, "Peer capacity: %d bytes, files=%d bytes, slots=%d, retention=%d h%n",
                capacity.availableBytes(), capacity.availableFileBytes(), capacity.availableSlots(),
                capacity.maxRetentionMillis() / 3600000);
        System.out.println("Signed snapshot, not a reservation.");
    }

    private void manageTextRelay(String[] parts) throws Exception {
        var old = runtime.getTextRelayPolicy();
        if (parts.length > 2)
            throw new IllegalArgumentException("Invalid relay policy command");
        if (parts.length == 2) {
            var next = switch (parts[0]) {
                case "text-relay" -> {
                    if (!parts[1].equals("on") && !parts[1].equals("off"))
                        throw new IllegalArgumentException("Expected on or off");
                    yield new io.github.q7nm.sencentra.routing.RelayPolicy.TextPolicy(parts[1].equals("on"),
                            old.contactsOnly(), old.bytesPerSecond());
                }
                case "relay-scope" -> {
                    if (!parts[1].equals("all") && !parts[1].equals("contacts"))
                        throw new IllegalArgumentException("Expected all or contacts");
                    yield new io.github.q7nm.sencentra.routing.RelayPolicy.TextPolicy(old.enabled(),
                            parts[1].equals("contacts"), old.bytesPerSecond());
                }
                case "traffic-limit" ->
                    new io.github.q7nm.sencentra.routing.RelayPolicy.TextPolicy(old.enabled(), old.contactsOnly(),
                            Math.multiplyExact(Long.parseLong(parts[1]), 1024L));
                default -> throw new IllegalArgumentException("Unknown relay setting");
            };
            runtime.setTextRelayPolicy(next);
        }
        var p = runtime.getTextRelayPolicy();
        System.out.println(
                "Text relay: " + (p.enabled() ? "on" : "off") + " scope=" + (p.contactsOnly() ? "contacts" : "all")
                        + " rate=" + (p.bytesPerSecond() == 0 ? "unlimited" : p.bytesPerSecond() / 1024 + " KiB/s"));
    }

    private void manageAvoidedRelays(String[] parts) throws Exception {
        if (parts[0].equals("relay-avoided")) {
            if (parts.length != 1)
                throw new IllegalArgumentException("Usage: relay-avoided");
            runtime.getAvoidedRelays().stream().sorted().forEach(System.out::println);
        } else {
            if (parts.length != 2)
                throw new IllegalArgumentException("Usage: " + parts[0] + " <nodeId>");
            runtime.setAvoidedRelay(parts[1], parts[0].equals("relay-avoid"));
        }
        System.out.println("Excluded intermediaries: " + runtime.getAvoidedRelays().size());
    }

    private void manageFileRate(String[] parts) throws SQLException {
        if (parts.length > 2)
            throw new IllegalArgumentException("Expected rate in KiB/s (1024..16384)");
        boolean forwarding = parts[0].equals("relay-rate");
        if (parts.length == 2) {
            long bytes = Math.multiplyExact(Long.parseLong(parts[1]), 1024L);
            if (forwarding)
                runtime.setFileRelayBytesPerSecond(bytes);
            else
                runtime.setRelaySendBytesPerSecond(bytes);
        }
        long rate = forwarding ? runtime.getFileRelayBytesPerSecond() : runtime.getRelaySendBytesPerSecond();
        System.out.println((forwarding ? "File relay per-peer rate: " : "Relayed file send rate: ")
                + rate / 1024 + " KiB/s");
    }

    private void manageRelayLimit(String[] parts) throws Exception {
        if (parts.length > 2) {
            throw new IllegalArgumentException("Usage: relay-limit [MiB]");
        }
        if (parts.length == 2) {
            long mib = Long.parseLong(parts[1]);
            if (mib < 0 || mib > 1_048_576) {
                throw new IllegalArgumentException("Invalid relay file limit in MiB");
            }
            runtime.setMaxRelayFileBytes(mib * 1024 * 1024);
        }
        System.out.println("Configured maximum relay file size: "
                + runtime.getMaxRelayFileBytes() / (1024 * 1024) + " MiB");
        System.out.println("This limit applies to files forwarded through this node, not direct transfers.");
    }

    private void connect(String[] parts) throws IOException {
        if (parts.length < 2) {
            throw new IllegalArgumentException("Usage: connect <host> [port]");
        }

        int port = parts.length == 3 ? Integer.parseInt(parts[2]) : NetworkLimits.DEFAULT_PORT;
        runtime.connect(parts[1], port);

        System.out.println(ConsoleColors.green("Connection started.")
                + " Waiting for peer authentication.");
    }

    private void disconnect(String[] parts) throws Exception {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: disconnect <nodeId>");
        }

        runtime.disconnect(parts[1]);
        System.out.println(ConsoleColors.green("Peer disconnected. Automatic reconnect disabled."));
    }

    private void printNeighbors() {
        var neighbors = runtime.getNeighbors();
        System.out.println(ConsoleColors.bold("Automatic reconnect neighbors"));

        for (var neighbor : neighbors) {
            String status = runtime.isConnected(neighbor.nodeId())
                    ? ConsoleColors.green("CONNECTED")
                    : ConsoleColors.gray("WAITING");
            System.out.println(status + "  " + ConsoleColors.cyan(neighbor.nodeId()));
            System.out.println("           " + ConsoleColors.gray(
                    neighbor.host() + ":" + neighbor.port()));
        }

        if (neighbors.isEmpty()) {
            System.out.println(ConsoleColors.gray("No remembered neighbors."));
        }
    }

    private void findFileRoute(String[] parts) throws Exception {
        if (parts.length != 3) {
            throw new IllegalArgumentException("Usage: file-route <nodeId> <MiB> [excludedNodeId ...]");
        }
        String[] options = parts[2].split("\\s+");
        long mib = Long.parseLong(options[0]);
        if (mib < 1 || mib > 1_048_576) {
            throw new IllegalArgumentException("Invalid file size in MiB");
        }
        var excluded = java.util.Arrays.asList(options).subList(1, options.length);
        var routes = runtime.findFileRoutes(parts[1], mib * 1024 * 1024, excluded)
                .get(35, TimeUnit.SECONDS);

        System.out.println(ConsoleColors.bold("Permitted file routes (" + mib + " MiB)"));
        for (int i = 0; i < routes.size(); i++) {
            Route route = routes.get(i);
            System.out.printf(Locale.ROOT, "%s hops=%d cost=%.1f %s%n",
                    i == 0 ? "[PRIMARY]" : "[BACKUP " + i + "]",
                    route.hopCount(), runtime.getRouteScore(route),
                    String.join(" -> ", route.path()));
        }
        System.out.println("Policy checked; no file was transferred.");
    }

    private void discover(String[] parts) throws IOException {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: discover <nodeId>");
        }

        String requestId = runtime.discoverRoute(parts[1]);
        System.out.println(ConsoleColors.green("Route discovery started.")
                + " Request ID: " + requestId);
    }

    private void probe(String[] parts) throws Exception {
        if (parts.length < 2) {
            throw new IllegalArgumentException("Usage: probe <nodeId> [rank]");
        }

        int rank = parts.length == 3 ? Integer.parseInt(parts[2]) : 1;
        boolean reachable = runtime.probeRoute(parts[1], rank).get(6, TimeUnit.SECONDS);

        System.out.println(reachable
                ? ConsoleColors.green("Route is reachable.")
                : ConsoleColors.red("Route is not reachable."));
    }

    private void establishSession(String[] parts) throws Exception {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: session <nodeId>");
        }

        System.out.println(ConsoleColors.blue(
                "Trying a direct connection, selecting the best route and establishing a secure session..."));
        runtime.getContactService().resolveContact(parts[1]).get(30, TimeUnit.SECONDS);
        System.out.println(ConsoleColors.green("Route ready. Secure session established."));
    }

    private void copyMessage(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: " + parts[0] + " <peerId> <messageId> [destinationId]");
        String[] target = parts[2].split("\\s+");
        boolean forward = parts[0].equals("forward") || parts[0].equals("file-forward");
        if (target.length != (forward ? 2 : 1))
            throw new IllegalArgumentException("Invalid copy command");
        String id = switch (parts[0]) {
            case "retry" -> runtime.getChatService().retryText(parts[1], target[0]).toCompletableFuture().get();
            case "forward" ->
                runtime.getChatService().forwardText(parts[1], target[0], target[1]).toCompletableFuture().get();
            case "file-retry" ->
                runtime.getFileOperations().retry(parts[1], target[0]).completion().toCompletableFuture().get();
            case "file-forward" -> runtime.getFileOperations().forward(parts[1], target[0], target[1]).completion()
                    .toCompletableFuture().get();
            default -> throw new IllegalArgumentException("Invalid copy command");
        };
        System.out.println("Copy/retry queued: " + id);
    }

    private void sendMessage(String[] parts) throws Exception {
        if (parts.length != 3) {
            throw new IllegalArgumentException("Usage: send <nodeId> <message>");
        }

        String messageId = runtime.getChatService()
                .sendMessage(parts[1], parts[2])
                .get(30, TimeUnit.SECONDS);

        System.out.println(ConsoleColors.green("Message saved to outbox.")
                + " Waiting for delivery. ID: " + ConsoleColors.gray(messageId));
    }

    private void replyMessage(String[] parts) throws Exception {
        if (parts.length != 3) {
            throw new IllegalArgumentException("Usage: reply <nodeId> <messageId> <text>");
        }
        String[] reply = parts[2].split("\\s+", 2);
        if (reply.length != 2 || reply[1].isBlank()) {
            throw new IllegalArgumentException("Usage: reply <nodeId> <messageId> <text>");
        }
        String messageId = runtime.getChatService()
                .sendMessage(parts[1], reply[1], reply[0])
                .get(30, TimeUnit.SECONDS);
        System.out.println(ConsoleColors.green("Reply saved to outbox.")
                + " ID: " + ConsoleColors.gray(messageId));
    }

    private void editMessage(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: edit <nodeId> <messageId> <text>");
        String[] edit = parts[2].split("\\s+", 2);
        if (edit.length != 2 || edit[1].isBlank()) {
            throw new IllegalArgumentException("Usage: edit <nodeId> <messageId> <text>");
        }
        long revision = runtime.getChatService().editMessage(parts[1], edit[0], edit[1])
                .get(30, TimeUnit.SECONDS);
        System.out.println(ConsoleColors.green("Edit queued.") + " Revision: " + revision);
    }

    private void deleteMessage(String[] parts) throws Exception {
        if (parts.length != 3) {
            throw new IllegalArgumentException("Usage: delete <nodeId> <messageId> [local|both]");
        }
        String[] deletion = parts[2].split("\\s+");
        if (deletion.length < 1 || deletion.length > 2
                || (deletion.length == 2 && !("local".equals(deletion[1]) || "both".equals(deletion[1])))) {
            throw new IllegalArgumentException("Usage: delete <nodeId> <messageId> [local|both]");
        }
        boolean both = deletion.length == 2 && "both".equals(deletion[1]);
        boolean changed = runtime.getChatService().deleteMessage(parts[1], deletion[0], both)
                .get(30, TimeUnit.SECONDS);
        if (!changed)
            throw new IllegalArgumentException("Message not found or deletion is not permitted");
        System.out.println(ConsoleColors.green(both ? "Deleted locally; remote deletion queued." : "Deleted locally."));
    }

    private void fileProgress(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: file-progress <transferId>");
        var progress = runtime.getFileOperations().attachmentAsync(parts[1]).toCompletableFuture().get()
                .orElseThrow(() -> new IllegalArgumentException("Unknown attachment"));
        System.out.println("File progress: " + progress.confirmedBytes() + "/" + progress.size()
                + " bytes; " + progress.phase()
                + "; localPaused=" + progress.localPaused() + "; remotePaused=" + progress.remotePaused()
                + "; localCopy=" + progress.localCopyAvailable() + "; exported=" + progress.exported());
    }

    private void saveFile(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: file-save <transferId> <path>");
        runtime.getFileOperations().export(parts[1], java.nio.file.Path.of(parts[2])).completion().toCompletableFuture()
                .get();
        System.out.println("File saved.");
    }

    private void removeFile(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: file-remove <transferId>");
        System.out.println(runtime.getFileOperations().remove(parts[1]).completion().toCompletableFuture().get()
                ? "Local file copy removed."
                : "No removable file copy.");
    }

    private void offerFile(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: file-offer <nodeId> <path>");
        var id = runtime.getFileOperations().offer(parts[1], java.nio.file.Path.of(parts[2]), "", null)
                .completion().toCompletableFuture().get();
        System.out.println("File offer queued: " + id);
    }

    private void offerImage(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: image-offer <nodeId> <original|compressed> <path>");
        String[] target = parts[2].split("\\s+", 2);
        if (target.length != 2)
            throw new IllegalArgumentException("Usage: image-offer <nodeId> <original|compressed> <path>");
        var mode = switch (target[0]) {
            case "original" -> io.github.q7nm.sencentra.files.image.ImageCompression.Mode.ORIGINAL;
            case "compressed" -> io.github.q7nm.sencentra.files.image.ImageCompression.Mode.COMPRESSED;
            default -> throw new IllegalArgumentException("Unknown image mode");
        };
        var id = runtime.getFileOperations().offerImage(parts[1], java.nio.file.Path.of(target[1]), mode, "", null)
                .completion().toCompletableFuture().get();
        System.out.println("File offer queued: " + id);
    }

    private void offerFileReply(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: file-reply <nodeId> <messageId> <path>");
        String[] target = parts[2].split("\\s+", 2);
        if (target.length != 2)
            throw new IllegalArgumentException("Usage: file-reply <nodeId> <messageId> <path>");
        var id = runtime.getFileOperations().offer(parts[1], java.nio.file.Path.of(target[1]), "", target[0])
                .completion().toCompletableFuture().get();
        System.out.println("File offer queued: " + id);
    }

    private void listFileOffers(String[] parts) throws Exception {
        int offset = parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
        if (parts.length > 2)
            throw new IllegalArgumentException("Usage: file-offers [offset]");
        for (var offer : runtime.getFileTransfers().list(50, offset)) {
            var file = offer.manifest();
            System.out.println(file.transferId() + " " + (offer.outgoing() ? "OUT" : "IN")
                    + " " + offer.state() + (offer.paused() && offer.state().name().equals("ACCEPTED") ? "/PAUSED" : "")
                    + " " + file.size() + " bytes " + file.fileName());
        }
    }

    private void decideFile(String[] parts, boolean accepted) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: file-accept|file-reject <transferId>");
        boolean changed = runtime.getFileOperations().decide(parts[1], accepted).completion().toCompletableFuture()
                .get();
        System.out.println(changed ? "File decision queued." : "File offer already decided.");
    }

    private void fileLifecycle(String[] parts, io.github.q7nm.sencentra.protocol.payload.files.FileControl.Type type)
            throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: file-pause|file-resume|file-cancel <transferId>");
        var operation = switch (type) {
            case PAUSE -> runtime.getFileOperations().pause(parts[1]);
            case RESUME -> runtime.getFileOperations().resume(parts[1]);
            case CANCEL -> runtime.getFileOperations().cancel(parts[1]);
            default -> throw new IllegalArgumentException("Invalid lifecycle command");
        };
        System.out.println(operation.completion().toCompletableFuture().get()
                ? "File lifecycle control queued."
                : "File lifecycle unchanged.");
    }

    private void typing(String[] parts) throws Exception {
        if (parts.length != 3 || !("on".equals(parts[2]) || "off".equals(parts[2]))) {
            throw new IllegalArgumentException("Usage: typing <nodeId> <on|off>");
        }
        boolean sent = runtime.getChatService().setTyping(parts[1], "on".equals(parts[2]))
                .get(5, TimeUnit.SECONDS);
        System.out.println("Typing signal sent: " + sent);
    }

    private void typingStatus(String[] parts) {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: typing-status <nodeId>");
        System.out.println("Typing: " + parts[1] + " "
                + runtime.getChatService().getTypingPeers().contains(parts[1]));
    }

    private static String safeProfileText(String value) {
        return value == null ? "" : value.replaceAll("[\\p{Cc}\\p{Cf}]", " ");
    }

    private void editProfileStatus(String line) throws Exception {
        var service = runtime.getProfileService();
        var old = service.get();
        String status = commandTail(line);
        service.updateText(old.description(), "-".equals(status) ? null : status, old.visibility());
        System.out.println("Profile status updated.");
    }

    private void editProfileAvatar(String line) throws Exception {
        var service = runtime.getProfileService();
        String path = commandTail(line);
        if ("-".equals(path)) {
            service.clearAvatar();
            System.out.println("Profile avatar removed.");
        } else {
            var profile = service.importAvatar(Path.of(path));
            System.out.println("Profile avatar updated: " + profile.avatar().length + " bytes");
        }
    }

    private void showProfileDetails(String[] parts) throws Exception {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: profile-details");
        var profile = runtime.getProfileService().get();
        System.out.println("Node ID: " + runtime.getNodeId());
        System.out.println("Public name: " + safeProfileText(runtime.getProfileName()));
        System.out.println("Description: " + safeProfileText(profile.description()));
        System.out.println("Status: " + safeProfileText(profile.status()));
        System.out.println("Avatar: " + (profile.avatar() == null ? "none" : profile.avatar().length + " bytes"));
        System.out.println("Visibility: " + profile.visibility());
    }

    private void showCachedProfile(String[] parts) {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: profile-cached <nodeId>");
        System.out.println("Cached profile: "
                + (runtime.getCachedPeerProfile(parts[1]).isPresent() ? "available" : "unavailable"));
    }

    private void editProfileDescription(String line) throws Exception {
        var service = runtime.getProfileService();
        var old = service.get();
        String description = commandTail(line);
        service.updateText("-".equals(description) ? null : description, old.status(), old.visibility());
        System.out.println("Profile description updated.");
    }

    private void editProfileVisibility(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: profile-visibility <local|contacts|public>");
        var service = runtime.getProfileService();
        var old = service.get();
        var visibility = io.github.q7nm.sencentra.app.profile.ProfileDetails.Visibility
                .valueOf(parts[1].toUpperCase(Locale.ROOT));
        service.updateText(old.description(), old.status(), visibility);
        System.out.println("Profile visibility: " + visibility);
    }

    private void fetchProfile(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: profile-fetch <nodeId>");
        var found = runtime.requestPeerProfile(parts[1]).toCompletableFuture().get(35, TimeUnit.SECONDS);
        if (found.isEmpty()) {
            System.out.println("Peer profile: unavailable");
            return;
        }
        var profile = found.get();
        System.out.println("Peer profile: available");
        System.out.println("  Description: "
                + (profile.description() == null ? "" : profile.description().replaceAll("[\\p{Cc}\\p{Cf}]", " ")));
        System.out.println(
                "  Status: " + (profile.status() == null ? "" : profile.status().replaceAll("[\\p{Cc}\\p{Cf}]", " ")));
        System.out.println("  Avatar: " + (profile.avatar() == null ? "none" : profile.avatar().length + " bytes"));
        System.out.println("  Revision: " + profile.revision());
    }

    private void managePrivacy(String[] parts) throws Exception {
        var p = runtime.getPrivacyPreferences();
        if (parts.length != 1) {
            if (parts.length != 3)
                throw new IllegalArgumentException(
                        "Usage: privacy [incoming all|contacts | read on|off | typing on|off]");
            var next = switch (parts[1]) {
                case "incoming" -> {
                    if (!"all".equals(parts[2]) && !"contacts".equals(parts[2]))
                        throw new IllegalArgumentException("Invalid incoming policy");
                    yield new io.github.q7nm.sencentra.app.privacy.PrivacyService.Preferences(
                            "contacts".equals(parts[2]), p.readReceipts(), p.typing());
                }
                case "read", "typing" -> {
                    if (!"on".equals(parts[2]) && !"off".equals(parts[2]))
                        throw new IllegalArgumentException("Expected on or off");
                    boolean enabled = "on".equals(parts[2]);
                    yield new io.github.q7nm.sencentra.app.privacy.PrivacyService.Preferences(p.contactsOnly(),
                            "read".equals(parts[1]) ? enabled : p.readReceipts(),
                            "typing".equals(parts[1]) ? enabled : p.typing());
                }
                default -> throw new IllegalArgumentException("Unknown privacy setting");
            };
            runtime.configurePrivacy(next);
        }
        p = runtime.getPrivacyPreferences();
        System.out.println("Privacy: incoming=" + (p.contactsOnly() ? "contacts" : "all")
                + " read=" + (p.readReceipts() ? "on" : "off") + " typing=" + (p.typing() ? "on" : "off"));
    }

    private void blockPeer(String[] parts, boolean blocked) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: " + (blocked ? "block" : "unblock") + " <nodeId>");
        runtime.setBlocked(parts[1], blocked);
        System.out.println(blocked ? "Peer blocked." : "Peer unblocked.");
    }

    private void printBlocked(String[] parts) {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: blocked");
        System.out.println("Blocked peers: " + runtime.getBlockedPeers().size());
        runtime.getBlockedPeers().stream().sorted().forEach(System.out::println);
    }

    private void manageNotifications(String[] parts) throws Exception {
        var service = runtime.getNotificationService();
        var p = service.preferences();
        if (parts.length != 1) {
            if (parts.length != 3 || !("on".equals(parts[2]) || "off".equals(parts[2])))
                throw new IllegalArgumentException(
                        "Usage: notifications [all|messages|files|previews|sound|sender on|off]");
            boolean v = "on".equals(parts[2]);
            var next = switch (parts[1]) {
                case "all" -> new io.github.q7nm.sencentra.app.notifications.NotificationPreferences(v,
                        p.messageAlerts(), p.fileAlerts(), p.previews(), p.sound(), p.sender());
                case "messages" -> new io.github.q7nm.sencentra.app.notifications.NotificationPreferences(p.enabled(),
                        v, p.fileAlerts(), p.previews(), p.sound(), p.sender());
                case "files" -> new io.github.q7nm.sencentra.app.notifications.NotificationPreferences(p.enabled(),
                        p.messageAlerts(), v, p.previews(), p.sound(), p.sender());
                case "previews" -> new io.github.q7nm.sencentra.app.notifications.NotificationPreferences(p.enabled(),
                        p.messageAlerts(), p.fileAlerts(), v, p.sound(), p.sender());
                case "sound" -> new io.github.q7nm.sencentra.app.notifications.NotificationPreferences(p.enabled(),
                        p.messageAlerts(), p.fileAlerts(), p.previews(), v, p.sender());
                case "sender" -> new io.github.q7nm.sencentra.app.notifications.NotificationPreferences(p.enabled(),
                        p.messageAlerts(), p.fileAlerts(), p.previews(), p.sound(), v);
                default -> throw new IllegalArgumentException("Unknown notification preference");
            };
            service.configure(next);
        }
        System.out.println("Notifications: " + service.preferences());
        System.out.println("Muted conversations: " + service.mutedPeers().size());
        System.out.println("System notification display will be integrated with the desktop UI.");
    }

    private void muteNotifications(String[] parts, boolean muted) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: " + (muted ? "mute" : "unmute") + " <nodeId>");
        runtime.getNotificationService().setMuted(parts[1], muted);
        System.out.println("Conversation notifications " + (muted ? "muted" : "enabled") + ".");
    }

    private void exportHistory(String line) throws Exception {
        String[] parts = line.trim().split("\\s+", 4);
        if (parts.length != 4)
            throw new IllegalArgumentException("Usage: history-export <nodeId> <txt|json> <path>");
        var format = io.github.q7nm.sencentra.messaging.HistoryExport.Format.valueOf(parts[2].toUpperCase(Locale.ROOT));
        System.out.println(
                "Warning: exported history will NOT be encrypted. Anyone with access to the file can read it.");
        System.out.print("Type EXPORT to confirm: ");
        System.out.flush();
        var terminal = PasswordInput.terminal();
        String confirmation = terminal == null ? input.readLine() : terminal.readLine();
        if (!"EXPORT".equals(confirmation)) {
            System.out.println("History export cancelled.");
            return;
        }
        var result = runtime.getChatService().exportHistory(parts[1], Path.of(parts[3]), format, true)
                .toCompletableFuture().get();
        System.out.println("History exported: " + result.path() + " (" + result.messages() + " messages)");
    }

    private void searchHistory(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: history-search <nodeId|*> <query>");
        historySearchQuery = null;
        historySearchCursor = null;
        historySearchPeer = "*".equals(parts[1]) ? null : parts[1];
        historySearchQuery = parts[2];
        printSearchPage(null);
    }

    private void nextHistorySearch(String[] parts) throws Exception {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: history-search-next");
        if (historySearchQuery == null || historySearchCursor == null) {
            System.out.println("No more history search pages.");
            return;
        }
        printSearchPage(historySearchCursor);
    }

    private void printSearchPage(io.github.q7nm.sencentra.messaging.model.HistorySearchPage.Cursor before)
            throws Exception {
        var page = runtime.getChatService().searchHistory(historySearchPeer, historySearchQuery, 20, before)
                .toCompletableFuture().get();
        historySearchCursor = page.next();
        System.out.println("History search results: " + page.hits().size() + " (scanned " + page.scanned() + ")");
        for (var hit : page.hits()) {
            String preview = hit.preview().replaceAll("\\p{Cntrl}", " ");
            String file = hit.fileName() == null ? "" : "[FILE " + hit.fileName().replaceAll("\\p{Cntrl}", " ") + "] ";
            System.out.println(Instant.ofEpochMilli(hit.createdAt()) + " " + (hit.outgoing() ? "YOU" : "PEER") + " "
                    + file + preview);
            System.out.println("  Peer: " + hit.peerId() + " | ID: " + hit.messageId()
                    + (hit.revision() > 0 ? " | edited v" + hit.revision() : ""));
        }
        if (page.next() != null)
            System.out.println("More history may match. Type history-search-next.");
        else {
            historySearchQuery = null;
            historySearchPeer = null;
            System.out.println("End of history search.");
        }
    }

    private void showHistory(String[] parts) throws Exception {
        if (parts.length < 2) {
            throw new IllegalArgumentException("Usage: history <nodeId> [limit] [offset]");
        }
        String[] page = parts.length == 3 ? parts[2].split("\\s+") : new String[0];
        if (page.length > 2) {
            throw new IllegalArgumentException("Usage: history <nodeId> [limit] [offset]");
        }
        int limit = page.length > 0 ? Integer.parseInt(page[0]) : 50;
        int offset = page.length > 1 ? Integer.parseInt(page[1]) : 0;

        List<ConversationMessage> messages = runtime.getChatService().getConversationHistory(parts[1], limit, offset);

        if (messages.isEmpty()) {
            System.out.println(ConsoleColors.gray("No saved messages on this page."));
            return;
        }

        System.out.println(ConsoleColors.bold("Conversation history"));
        for (ConversationMessage message : messages) {
            String direction = message.outgoing() ? "YOU" : "PEER";
            String timestamp = Instant.ofEpochMilli(message.createdAt()).toString();

            System.out.println(ConsoleColors.gray(timestamp)
                    + " " + ConsoleColors.cyan(direction)
                    + " " + historyText(message)
                    + (message.edited() ? " " + ConsoleColors.gray("(edited v" + message.revision() + ")") : "")
                    + " " + ConsoleColors.gray("[" + message.status() + "]"));
            System.out.println(ConsoleColors.gray("  ID: " + message.messageId()
                    + (message.replyToMessageId() == null ? ""
                            : " | Reply to: " + message.replyToMessageId())));
        }

        runtime.getChatService().markRead(parts[1], messages.stream()
                .filter(nonnullValue -> java.util.Objects.requireNonNull(nonnullValue).unread())
                .map(nonnullValue -> java.util.Objects.requireNonNull(nonnullValue).messageId()).toList());
    }

    private String historyText(ConversationMessage message) {
        var file = message.attachment();
        String prefix = message.forwarded() ? "[FORWARDED] " : "";
        if (file == null)
            return prefix + message.text();
        return prefix + "[FILE " + file.fileName() + " | " + file.size() + " bytes | "
                + (file.delivered() ? "DELIVERED" : file.state()) + (file.paused() ? "/PAUSED" : "")
                + (file.delivered() && !file.localCopyAvailable() ? " | local copy removed" : "") + "]"
                + (message.text().isEmpty() ? "" : " " + message.text());
    }

    private void changeConversationState(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: " + parts[0] + " <nodeId>");
        var service = runtime.getChatService();
        var current = service.conversationState(parts[1]);
        var next = switch (parts[0]) {
            case "pin" -> io.github.q7nm.sencentra.storage.messaging.MessageStorage.ConversationState.PINNED;
            case "archive" -> io.github.q7nm.sencentra.storage.messaging.MessageStorage.ConversationState.ARCHIVED;
            case "unpin" ->
                current == io.github.q7nm.sencentra.storage.messaging.MessageStorage.ConversationState.PINNED
                        ? io.github.q7nm.sencentra.storage.messaging.MessageStorage.ConversationState.NORMAL
                        : current;
            case "unarchive" ->
                current == io.github.q7nm.sencentra.storage.messaging.MessageStorage.ConversationState.ARCHIVED
                        ? io.github.q7nm.sencentra.storage.messaging.MessageStorage.ConversationState.NORMAL
                        : current;
            default -> throw new IllegalArgumentException("Invalid conversation action");
        };
        if (current != next)
            service.setConversationState(parts[1], next).toCompletableFuture().get();
        System.out.println("Conversation state: " + next);
    }

    private void clearHistory(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: history-clear <nodeId>");
        System.out.println(
                "Warning: local messages and internal file copies will be removed; active transfers cancelled. Export any files you want to keep first.");
        System.out.print("Type CLEAR to confirm: ");
        System.out.flush();
        var terminal = PasswordInput.terminal();
        String confirmation = terminal == null ? input.readLine() : terminal.readLine();
        if (!"CLEAR".equals(confirmation)) {
            System.out.println("History clearance cancelled.");
            return;
        }
        int count = runtime.getChatService().clearHistory(parts[1], true).toCompletableFuture().get();
        System.out.println("History cleared: " + count + " messages.");
    }

    private void showChats(String[] parts, boolean archived) throws Exception {
        int limit = parts.length > 1 ? Integer.parseInt(parts[1]) : 50;
        int offset = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
        var chats = runtime.getChatService().getConversations(limit, offset, archived);

        System.out.println(ConsoleColors.bold(archived ? "Archived conversations" : "Conversations"));
        for (var chat : chats) {
            var last = chat.lastMessage();
            String preview = historyText(last).replaceAll("\\p{Cntrl}", " ").strip();
            if (preview.length() > 80) {
                int end = preview.offsetByCodePoints(0,
                        Math.min(80, preview.codePointCount(0, preview.length())));
                preview = preview.substring(0, end) + "...";
            }

            System.out.println((chat.pinned() ? "[PIN] " : "") + ConsoleColors.bold(chat.label())
                    + (chat.unreadCount() > 0
                            ? "  " + ConsoleColors.cyan("[" + chat.unreadCount() + " unread]")
                            : ""));
            if (!chat.label().equals(chat.peerId())) {
                System.out.println("  " + ConsoleColors.gray(chat.peerId()));
            }
            System.out.println("  " + (last.outgoing() ? "YOU: " : "")
                    + preview + " " + ConsoleColors.gray("[" + last.status() + "]"));
            System.out.println("  " + ConsoleColors.gray(Instant.ofEpochMilli(last.createdAt()).toString()));
        }
        if (chats.isEmpty()) {
            System.out.println(ConsoleColors.gray("No conversations on this page."));
        }
    }

    private void markRead(String[] parts) throws Exception {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: read <nodeId>");
        }
        int changed = runtime.getChatService().markConversationRead(parts[1]);
        System.out.println(ConsoleColors.green("Marked as read: " + changed));
    }

    private void printStatus() throws Exception {
        System.out.println(ConsoleColors.bold("Node status"));
        System.out.println("Node ID: " + ConsoleColors.cyan(runtime.getNodeId()));
        System.out.println("Listening: " + runtime.getBindHost() + " (TCP " + runtime.getPort() + ")");
        System.out.println("Advertised addresses: " + runtime.getAdvertisedHost());
        System.out.println("Connected peers: " + runtime.getConnectedPeerCount());
        System.out.println("Known peers: " + runtime.getKnownPeerCount());
        System.out.println("Known routes: " + runtime.getRouteCount());
    }

    private void printPeers() throws Exception {
        List<PeerInfo> peers = runtime.getKnownPeers();

        if (peers.isEmpty()) {
            System.out.println(ConsoleColors.gray("No known peers."));
            return;
        }

        System.out.println(ConsoleColors.bold("Known peers"));

        for (PeerInfo peer : peers) {
            String status = runtime.isConnected(peer.nodeId())
                    ? ConsoleColors.green("ONLINE")
                    : ConsoleColors.gray("OFFLINE");

            String name = runtime.getPeerLabel(peer.nodeId());

            if (name.equals(peer.nodeId())) {
                System.out.println(status + "  " + ConsoleColors.cyan(peer.nodeId()));
            } else {
                System.out.println(status + "  " + ConsoleColors.bold(name));
                System.out.println("         " + ConsoleColors.gray(peer.nodeId()));
            }
        }
    }

    private void printDirectory(String[] parts, boolean contacts) throws Exception {
        String query = parts.length == 1 ? "" : parts[1] + (parts.length == 3 ? " " + parts[2] : "");
        printDirectoryPage(contacts, query, 0);
    }

    private void searchDirectoryPage(String[] parts) throws Exception {
        if (parts.length < 2)
            throw new IllegalArgumentException("Usage: search-page <offset> [query]");
        printDirectoryPage(false, parts.length == 3 ? parts[2] : "", Integer.parseInt(parts[1]));
    }

    private void printDirectoryPage(boolean contacts, String query, int offset) throws Exception {
        if (!contacts)
            lastDiscoveredPage = List.of();
        List<DirectoryEntry> entries = contacts
                ? runtime.getContactService().getContacts(query, 100, offset)
                : runtime.getContactService().searchDiscovered(query, 100, offset);
        if (!contacts)
            lastDiscoveredPage = List.copyOf(entries);
        System.out.println(ConsoleColors.bold(contacts ? "Contacts" : "Discovered nodes"));
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            String status = entry.directlyConnected() ? "DIRECT" : entry.discovered() ? "KNOWN" : "UNRESOLVED";
            System.out.println((contacts ? "" : (i + 1) + ". ") + status + "  "
                    + ConsoleColors.bold(safeProfileText(entry.label())));
            if (!entry.label().equals(entry.nodeId()))
                System.out.println("        " + ConsoleColors.gray(entry.nodeId()));
            if (entry.manualHost() != null)
                System.out.println("        "
                        + ConsoleColors.gray("Manual address: " + entry.manualHost() + ":" + entry.manualPort()));
        }
        if (entries.isEmpty())
            System.out.println(ConsoleColors.gray("No matching entries."));
        if (entries.size() == 100)
            System.out.println(ConsoleColors.gray("More entries may exist. Offset: " + ((long) offset + 100)));
    }

    private void addSelected(String[] parts) throws Exception {
        if (parts.length < 2)
            throw new IllegalArgumentException("Usage: add-selected <row> [nickname]");
        int index = Integer.parseInt(parts[1]) - 1;
        if (index < 0 || index >= lastDiscoveredPage.size())
            throw new IllegalArgumentException("Invalid discovered row");
        String id = lastDiscoveredPage.get(index).nodeId();
        lastDiscoveredPage = List.of();
        addContact(parts.length == 3 ? new String[] { "add", id, parts[2] } : new String[] { "add", id });
    }

    private void addContact(String[] parts) throws Exception {
        if (parts.length < 2) {
            throw new IllegalArgumentException("Usage: add <nodeId> [nickname]");
        }
        runtime.getContactService().addContact(parts[1],
                parts.length == 3 ? parts[2] : null);
        System.out.println(ConsoleColors.green("Contact saved."));
        try {
            runtime.getContactService().resolveContact(parts[1]).get(30, TimeUnit.SECONDS);
            System.out.println(ConsoleColors.green("Contact resolved. Secure session established."));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw exception;
        } catch (Exception exception) {
            System.out.println(ConsoleColors.yellow("Contact saved, but resolution failed: ")
                    + rootMessage(exception));
            System.out.println("Retry with session <nodeId> or set a manual address.");
        }
    }

    private void removeContact(String[] parts) throws Exception {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: remove <nodeId>");
        }
        runtime.getContactService().removeContact(parts[1]);
        System.out.println(ConsoleColors.green("Contact removed."));
    }

    private void setContactAddress(String[] parts) throws Exception {
        if (parts.length != 3) {
            throw new IllegalArgumentException("Usage: address <nodeId> <host> <port> or address <nodeId> -");
        }
        if (parts[2].equals("-")) {
            runtime.getContactService().setManualAddress(parts[1], null, null);
        } else {
            String[] address = parts[2].split("\\s+", 2);
            if (address.length != 2) {
                throw new IllegalArgumentException("Host and port are required");
            }
            runtime.getContactService().setManualAddress(parts[1],
                    address[0], Integer.parseInt(address[1]));
        }
        System.out.println(ConsoleColors.green("Manual address updated."));
    }

    private void renamePeer(String[] parts) throws Exception {
        if (parts.length != 3) {
            throw new IllegalArgumentException("Usage: rename <nodeId> <name|->");
        }

        String nickname = parts[2].equals("-") ? null : parts[2];
        runtime.renamePeer(parts[1], nickname);

        System.out.println(nickname == null
                ? ConsoleColors.green("Contact name cleared.")
                : ConsoleColors.green("Contact renamed to ") + nickname);
    }

    private void manageProfile(String[] parts) throws Exception {
        if (parts.length == 1) {
            String profileName = runtime.getProfileName();

            System.out.println(profileName == null
                    ? ConsoleColors.gray("No public profile name is set.")
                    : "Public profile name: " + ConsoleColors.bold(profileName));
            return;
        }

        if (parts.length != 2 && parts.length != 3) {
            throw new IllegalArgumentException("Usage: profile <name|->");
        }

        String profileName = parts.length == 2 ? parts[1] : parts[1] + " " + parts[2];

        if (profileName.equals("-")) {
            runtime.setProfileName(null);
            System.out.println(ConsoleColors.green("Public profile name cleared."));
            return;
        }

        runtime.setProfileName(profileName);
        System.out.println(ConsoleColors.green("Public profile name updated.")
                + " It will be shared with connected peers.");
    }

    private void printStatistics() {
        var stats = runtime.getNetworkStatistics();
        System.out.println(ConsoleColors.bold("Network statistics (since startup)"));
        System.out.println("Uptime: " + stats.uptimeSeconds() + " s");
        System.out.println("Connected peers: " + runtime.getConnectedPeerCount());
        System.out.println("Sent: " + stats.sentFrames() + " frames, " + stats.sentBytes() + " bytes");
        System.out.println("Received: " + stats.receivedFrames() + " frames, " + stats.receivedBytes() + " bytes");
        System.out.println("Rejected frames: " + stats.rejectedFrames());
        System.out.println("Rate-limited control packets: " + stats.rejectedControlPackets());
        System.out.println("Invalid decoded packets: " + stats.invalidPackets());
        System.out.println("Originated routed packets: " + stats.originatedPackets()
                + ", " + stats.originatedBytes() + " bytes");
        System.out.println("Relayed routed packets: " + stats.relayedPackets()
                + ", " + stats.relayedBytes() + " bytes");
        System.out.println("Locally processed routed packets: " + stats.deliveredPackets());
        System.out.println("Failed forwarding attempts: " + stats.failedForwardings());
        System.out.println("Route probes: " + stats.successfulProbes() + " successful, "
                + stats.failedProbes() + " failed");
    }

    private void printRoutes() {
        List<Route> routes = runtime.getRoutes();

        if (routes.isEmpty()) {
            System.out.println(ConsoleColors.gray("No routes found."));
            return;
        }

        System.out.println(ConsoleColors.bold("Known routes"));

        String previousDestination = null;
        int rank = 0;
        for (Route route : routes) {
            if (!route.destinationId().equals(previousDestination)) {
                previousDestination = route.destinationId();
                rank = 1;
            } else {
                rank++;
            }
            String quality = runtime.getRouteMetrics(route.path())
                    .map(metrics -> String.format(Locale.ROOT,
                            "  rtt=%s  probes=%d/%d",
                            Double.isNaN(metrics.smoothedRttMillis()) ? "n/a"
                                    : String.format(Locale.ROOT, "%.1f ms", metrics.smoothedRttMillis()),
                            metrics.successes(), metrics.successes() + metrics.failures()))
                    .orElse("  rtt=n/a");
            System.out.println(
                    ConsoleColors.cyan(route.destinationId())
                            + (rank == 1 ? "  [PRIMARY]" : "  [BACKUP " + (rank - 1) + "]")
                            + "  hops=" + route.hopCount()
                            + String.format(Locale.ROOT, "  cost=%.1f", runtime.getRouteScore(route))
                            + quality
                            + "  " + ConsoleColors.green(String.join(" -> ", route.path())));
        }
    }

    private void printIncomingMessage(ReceivedMessage message) {
        synchronized (System.out) {
            String label;

            try {
                label = runtime.getPeerLabel(message.sourceId());
            } catch (Exception exception) {
                label = message.sourceId();
            }

            System.out.println();
            System.out.println(ConsoleColors.magenta("[NEW MESSAGE]")
                    + " from " + ConsoleColors.bold(label));
            System.out.println(ConsoleColors.gray(message.sourceId()));
            System.out.println(ConsoleColors.gray("ID: " + message.messageId()));
            if (message.replyToMessageId() != null) {
                System.out.println(ConsoleColors.gray("Reply to: " + message.replyToMessageId()));
            }
            System.out.println(ConsoleColors.bold(message.text()));
            printPrompt();
        }
    }

    private void printDeliveryConfirmation(String messageId) {
        synchronized (System.out) {
            System.out.println();
            System.out.println(ConsoleColors.green("[DELIVERED]")
                    + " Message " + ConsoleColors.gray(messageId));
            printPrompt();
        }
    }

    private void printPrompt() {
        System.out.print(ConsoleColors.bold(ConsoleColors.cyan("sencentra> ")));
        System.out.flush();
    }

    private void printHelp() {
        System.out.println(ConsoleColors.bold("Available commands:"));
        printCommand("help", "Show this help");
        printCommand("status", "Show node status");
        printCommand("password", "Change master password using interactive prompts");
        printCommand("backup <path>", "Create a manual encrypted .sencentrabackup archive");
        printCommand("backup-key <path>", "Generate a separate private recovery key file");
        printCommand("backup-auto-key <path|->", "Configure or disable recovery key for backups");
        printCommand("backup-auto <hours> <versions> <directory> | off", "Configure automatic backups");
        printCommand("backup-categories <default|none|comma-separated categories>", "Select backup contents");
        printCommand("backup-status", "Show backup policy and last automatic result");
        printCommand("stats", "Show network traffic and route probe statistics");
        printCommand("peers", "Show known peers");
        printCommand("neighbors", "Show saved automatic reconnect neighbors");
        printCommand("lan [on|off]", "Show LAN peers or enable/disable discovery");
        printCommand("contacts [query]", "Show saved contacts");
        printCommand("search [query]", "Search discovered nodes");
        printCommand("search-page <offset> [query]", "Browse discovered nodes");
        printCommand("add-selected <row> [nickname]", "Save a node from the last discovered page");
        printCommand("add <nodeId> [nickname]", "Save a contact");
        printCommand("remove <nodeId>", "Remove a saved contact");
        printCommand("address <nodeId> <host> <port>", "Set a private manual address");
        printCommand("address <nodeId> -", "Clear the manual address");
        printCommand("rename <nodeId> <name|->", "Set or clear a local contact name");
        printCommand("profile [name| -]", "Set, show or clear your public profile name");
        printCommand("storage-limit [totalMiB fileMiB]", "Show or set relay storage quotas");
        printCommand("storage", "Report physical and logical storage usage");
        printCommand("storage-local-limit [MiB]", "Show or set local file quota");
        printCommand("storage-retention [days]", "Set local attachment retention (0 disables)");
        printCommand("storage-clean <exported|all> <minimumAgeDays>",
                "Remove delivered local copies after confirmation");
        printCommand("storage-optimize", "Reclaim unused SQLite pages after confirmation");
        printCommand("storage-peer <nodeId>", "Query connected peer storage capacity");
        printCommand("relay-limit [MiB]", "Configure transit file route limit (0 disables files)");
        printCommand("relay-rate [KiB/s]", "Set file transit rate per peer (1024..16384, total twice this rate)");
        printCommand("relay-send-rate [KiB/s]", "Set own relayed file send rate (1024..16384)");
        printCommand("text-relay [on|off]",
                "Configure encrypted non-file-chunk transit and new offline message storage");
        printCommand("traffic-limit [KiB/s]", "Limit non-file-chunk transit (0 unlimited, 128..65536)");
        printCommand("relay-scope [all|contacts]", "Configure origin admission for text relay");
        printCommand("relay-avoid <nodeId>", "Avoid an intermediary in routes and new offline placements");
        printCommand("relay-allow <nodeId>", "Remove intermediary exclusion");
        printCommand("relay-avoided", "List excluded intermediaries");
        printCommand("file-route <nodeId> <MiB> [excludedNodeId ...]", "Find permitted file routes");
        printCommand("connect <host> [port]", "Connect and remember the authenticated neighbor");
        printCommand("disconnect <nodeId>", "Disconnect and forget automatic reconnect");
        printCommand("routes", "Show known routes");
        printCommand("discover <nodeId>", "Discover a route");
        printCommand("probe <nodeId> [rank]", "Check a specific route (1 = primary)");
        printCommand("session <nodeId>", "Find a route and establish a secure session");
        printCommand("send <nodeId> <message>", "Save an encrypted message for delivery");
        printCommand("retry <peerId> <messageId>", "Retry expired outgoing text");
        printCommand("forward <peerId> <messageId> <destinationId>", "Forward current text");
        printCommand("file-retry <peerId> <transferId>", "Retry expired file if a complete local copy exists");
        printCommand("file-forward <peerId> <transferId> <destinationId>", "Forward verified local file copy");
        printCommand("reply <nodeId> <messageId> <text>", "Reply to a message in this conversation");
        printCommand("edit <nodeId> <messageId> <text>", "Edit your own message");
        printCommand("delete <nodeId> <messageId> [local|both]", "Delete locally or revoke your own message");
        printCommand("file-offer <nodeId> <path>", "Prepare and offer an encrypted file");
        printCommand("image-offer <nodeId> <original|compressed> <path>",
                "Offer an original or explicitly compressed image");
        printCommand("file-reply <nodeId> <messageId> <path>", "Reply with an encrypted file");
        printCommand("file-offers [offset]", "List incoming and outgoing file offers");
        printCommand("file-accept <transferId>", "Reserve space and accept a file offer");
        printCommand("file-reject <transferId>", "Reject a file offer");
        printCommand("file-pause <transferId>", "Pause accepted file transfer");
        printCommand("file-resume <transferId>", "Release your pause");
        printCommand("file-cancel <transferId>", "Cancel unfinished file transfer");
        printCommand("file-progress <transferId>", "Show confirmed file progress");
        printCommand("file-save <transferId> <path>", "Export a received verified file");
        printCommand("file-remove <transferId>", "Remove local file copy or cancel active transfer, retaining history");
        printCommand("typing <nodeId> <on|off>", "Send an ephemeral typing signal");
        printCommand("typing-status <nodeId>", "Show current typing state");
        printCommand("chats [limit] [offset]", "List conversations and unread counts");
        printCommand("archived [limit] [offset]", "List archived conversations");
        printCommand("pin <nodeId>", "Pin a conversation");
        printCommand("unpin <nodeId>", "Unpin a conversation");
        printCommand("archive <nodeId>", "Archive and unpin a conversation");
        printCommand("unarchive <nodeId>", "Restore an archived conversation");
        printCommand("history-clear <nodeId>", "Clear local history and file copies after confirmation");
        printCommand("history <nodeId> [limit] [offset]", "Show history and mark displayed messages as read");
        printCommand("history-search <nodeId|*> <query>", "Search local history without marking as read");
        printCommand("history-search-next", "Continue the previous history search");
        printCommand("profile-description <text|->", "Set profile description");
        printCommand("profile-status <text|->", "Set short profile status");
        printCommand("profile-avatar <path|->", "Import or remove profile avatar");
        printCommand("profile-details", "Show local expanded profile");
        printCommand("profile-cached <nodeId>", "Check cached peer profile");
        printCommand("profile-visibility <local|contacts|public>", "Set expanded profile visibility");
        printCommand("profile-fetch <nodeId>", "Request an authenticated peer profile");
        printCommand("notifications [all|messages|files|previews|sound|sender on|off]",
                "Configure desktop notification preferences");
        printCommand("privacy [incoming all|contacts | read on|off | typing on|off]",
                "Configure incoming and outgoing privacy");
        printCommand("block <nodeId>", "Block new incoming messages and file offers from a peer");
        printCommand("unblock <nodeId>", "Unblock a peer");
        printCommand("blocked", "List blocked peers");
        printCommand("mute <nodeId>", "Mute notifications for a conversation");
        printCommand("unmute <nodeId>", "Unmute notifications for a conversation");
        printCommand("history-export <nodeId> <txt|json> <path>",
                "Export readable unencrypted history after confirmation");
        printCommand("read <nodeId>", "Mark the whole conversation as read");
        printCommand("quit", "Stop Sencentra");
    }

    private void printCommand(String command, String description) {
        System.out.printf("  %-36s %s%n",
                ConsoleColors.yellow(command),
                ConsoleColors.gray(description));
    }

    private String rootMessage(Throwable error) {
        Throwable current = error;

        while (current.getCause() != null) {
            current = current.getCause();
        }

        return current.getMessage() == null
                ? current.getClass().getSimpleName()
                : current.getMessage();
    }
}
