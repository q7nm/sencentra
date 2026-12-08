package io.github.q7nm.sencentra.cli;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import io.github.q7nm.sencentra.app.AppEvent;
import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.messaging.model.ReceivedMessage;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;

public final class ConsoleApplication implements AutoCloseable {

    private final NodeRuntime runtime;
    private final BufferedReader input;
    private final ChatCommands chat;
    private final FileCommands file;
    private final NetworkCommands network;
    private final ProfileCommands profile;
    private final StorageCommands storage;
    private final BackupCommands backup;
    private final Runnable unsubscribe;

    public ConsoleApplication(NodeRuntime runtime, BufferedReader input) {
        if (runtime == null || input == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }

        this.runtime = runtime;
        this.input = input;
        this.chat = new ChatCommands(runtime, input);
        this.file = new FileCommands(runtime);
        this.network = new NetworkCommands(runtime);
        this.profile = new ProfileCommands(runtime, input);
        this.storage = new StorageCommands(runtime, input);
        this.backup = new BackupCommands(runtime);
        this.unsubscribe = runtime.subscribe(this::handleEvent);
    }

    private void handleEvent(AppEvent event) {
        switch (event) {
            case AppEvent.MessageReceived(var message) -> printIncomingMessage(message);
            case AppEvent.MessageDelivered(var messageId) -> printDeliveryConfirmation(messageId);
            case null, default -> {
            }
        }
    }

    @Override
    public void close() {
        unsubscribe.run();
    }

    public void run() throws IOException {
        while (true) {
            printPrompt();

            Console console = PasswordInput.terminal();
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
                case "status" -> network.printStatus();
                case "password" -> profile.changePassword(parts);
                case "backup" -> backup.createBackup(line);
                case "backup-key" -> backup.generateBackupKey(line);
                case "backup-auto-key" -> backup.configureBackupKey(line);
                case "backup-auto" -> backup.configureAutomaticBackup(line);
                case "backup-categories" -> backup.configureBackupCategories(parts);
                case "backup-status" -> backup.showBackupStatus(parts);
                case "stats" -> network.printStatistics();
                case "peers" -> network.printPeers();
                case "neighbors" -> network.printNeighbors();
                case "lan" -> network.manageLan(parts);
                case "contacts" -> profile.printDirectory(parts, true);
                case "search" -> profile.printDirectory(parts, false);
                case "search-page" -> profile.searchDirectoryPage(parts);
                case "add-selected" -> profile.addSelected(parts);
                case "add" -> profile.addContact(parts);
                case "remove" -> profile.removeContact(parts);
                case "address" -> profile.setContactAddress(parts);
                case "rename" -> profile.renamePeer(parts);
                case "profile-description" -> profile.editProfileDescription(line);
                case "profile-status" -> profile.editProfileStatus(line);
                case "profile-avatar" -> profile.editProfileAvatar(line);
                case "profile-details" -> profile.showProfileDetails(parts);
                case "profile-cached" -> profile.showCachedProfile(parts);
                case "profile-visibility" -> profile.editProfileVisibility(parts);
                case "profile-fetch" -> profile.fetchProfile(parts);
                case "profile" -> profile.manageProfile(parts);
                case "relay-limit" -> network.manageRelayLimit(parts);
                case "relay-rate", "relay-send-rate" -> network.manageFileRate(parts);
                case "text-relay", "traffic-limit", "relay-scope" -> network.manageTextRelay(parts);
                case "relay-avoid", "relay-allow", "relay-avoided" -> network.manageAvoidedRelays(parts);
                case "storage-limit" -> storage.manageStorageLimit(parts);
                case "storage" -> storage.showStorage(parts);
                case "storage-local-limit", "storage-retention" -> storage.manageLocalStorage(parts);
                case "storage-clean" -> storage.cleanStorage(parts);
                case "storage-optimize" -> storage.optimizeStorage(parts);
                case "storage-peer" -> storage.queryStoragePeer(parts);
                case "routes" -> network.printRoutes();
                case "connect" -> network.connect(parts);
                case "disconnect" -> network.disconnect(parts);
                case "discover" -> network.discover(parts);
                case "file-route" -> file.findFileRoute(parts);
                case "probe" -> network.probe(parts);
                case "session" -> chat.establishSession(parts);
                case "send" -> chat.sendMessage(parts);
                case "retry", "forward", "file-forward", "file-retry" -> chat.copyMessage(parts);
                case "reply" -> chat.replyMessage(parts);
                case "edit" -> chat.editMessage(parts);
                case "delete" -> chat.deleteMessage(parts);
                case "file-offer" -> file.offerFile(parts);
                case "image-offer" -> file.offerImage(parts);
                case "file-reply" -> file.offerFileReply(parts);
                case "file-offers" -> file.listFileOffers(parts);
                case "file-accept" -> file.decideFile(parts, true);
                case "file-reject" -> file.decideFile(parts, false);
                case "file-pause" -> file.fileLifecycle(parts, FileControl.Type.PAUSE);
                case "file-resume" -> file.fileLifecycle(parts, FileControl.Type.RESUME);
                case "file-cancel" -> file.fileLifecycle(parts, FileControl.Type.CANCEL);
                case "file-progress" -> file.fileProgress(parts);
                case "file-save" -> file.saveFile(parts);
                case "file-remove" -> file.removeFile(parts);
                case "typing" -> chat.typing(parts);
                case "typing-status" -> chat.typingStatus(parts);
                case "history" -> chat.showHistory(parts);
                case "history-search" -> chat.searchHistory(parts);
                case "history-export" -> chat.exportHistory(line);
                case "notifications" -> profile.manageNotifications(parts);
                case "privacy" -> profile.managePrivacy(parts);
                case "block" -> profile.blockPeer(parts, true);
                case "unblock" -> profile.blockPeer(parts, false);
                case "blocked" -> profile.printBlocked(parts);
                case "mute" -> profile.muteNotifications(parts, true);
                case "unmute" -> profile.muteNotifications(parts, false);
                case "history-search-next" -> chat.nextHistorySearch(parts);
                case "chats" -> chat.showChats(parts, false);
                case "archived" -> chat.showChats(parts, true);
                case "pin", "unpin", "archive", "unarchive" -> chat.changeConversationState(parts);
                case "history-clear" -> chat.clearHistory(parts);
                case "read" -> chat.markRead(parts);
                case "quit", "exit" -> {
                    return false;
                }
                default -> System.out
                        .println(ConsoleColors.red("Unknown command.") + " Type " + ConsoleColors.yellow("help") + ".");
            }
        } catch (Exception exception) {
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }

            System.out.println(ConsoleColors.red("Error: ") + CommandText.rootMessage(exception));
        }

        return true;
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
            System.out.println(ConsoleColors.magenta("[NEW MESSAGE]") + " from " + ConsoleColors.bold(label));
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
            System.out.println(ConsoleColors.green("[DELIVERED]") + " Message " + ConsoleColors.gray(messageId));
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
        System.out.printf("  %-36s %s%n", ConsoleColors.yellow(command), ConsoleColors.gray(description));
    }

}
