package io.github.q7nm.sencentra.cli;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.util.Locale;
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

        System.out.println(ConsoleColors.gray(tr("Stopping Sencentra...")));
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
                        .println(ConsoleColors.red(tr("Unknown command.")) + tr(" Type ") + ConsoleColors.yellow("help") + ".");
            }
        } catch (Exception exception) {
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }

            System.out.println(ConsoleColors.red(tr("Error: ")) + CommandText.rootMessage(exception));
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
            System.out.println(ConsoleColors.magenta(tr("[NEW MESSAGE]")) + tr(" from ") + ConsoleColors.bold(label));
            System.out.println(ConsoleColors.gray(message.sourceId()));
            System.out.println(ConsoleColors.gray(tr("ID: ") + message.messageId()));
            if (message.replyToMessageId() != null) {
                System.out.println(ConsoleColors.gray(tr("Reply to: ") + message.replyToMessageId()));
            }
            System.out.println(ConsoleColors.bold(message.text()));
            printPrompt();
        }
    }

    private void printDeliveryConfirmation(String messageId) {
        synchronized (System.out) {
            System.out.println();
            System.out.println(ConsoleColors.green(tr("[DELIVERED]")) + tr(" Message ") + ConsoleColors.gray(messageId));
            printPrompt();
        }
    }

    private void printPrompt() {
        System.out.print(ConsoleColors.bold(ConsoleColors.cyan(tr("sencentra> "))));
        System.out.flush();
    }

    private void printHelp() {
        System.out.println(ConsoleColors.bold(tr("Available commands:")));
        printCommand("help", tr("Show this help"));
        printCommand("status", tr("Show node status"));
        printCommand("password", tr("Change master password using interactive prompts"));
        printCommand("backup <path>", tr("Create a manual encrypted .sencentrabackup archive"));
        printCommand("backup-key <path>", tr("Generate a separate private recovery key file"));
        printCommand("backup-auto-key <path|->", tr("Configure or disable recovery key for backups"));
        printCommand("backup-auto <hours> <versions> <directory> | off", tr("Configure automatic backups"));
        printCommand("backup-categories <default|none|comma-separated categories>", tr("Select backup contents"));
        printCommand("backup-status", tr("Show backup policy and last automatic result"));
        printCommand("stats", tr("Show network traffic and route probe statistics"));
        printCommand("peers", tr("Show known peers"));
        printCommand("neighbors", tr("Show saved automatic reconnect neighbors"));
        printCommand("lan [on|off]", tr("Show LAN peers or enable/disable discovery"));
        printCommand("contacts [query]", tr("Show saved contacts"));
        printCommand("search [query]", tr("Search discovered nodes"));
        printCommand("search-page <offset> [query]", tr("Browse discovered nodes"));
        printCommand("add-selected <row> [nickname]", tr("Save a node from the last discovered page"));
        printCommand("add <nodeId> [nickname]", tr("Save a contact"));
        printCommand("remove <nodeId>", tr("Remove a saved contact"));
        printCommand("address <nodeId> <host> <port>", tr("Set a private manual address"));
        printCommand("address <nodeId> -", tr("Clear the manual address"));
        printCommand("rename <nodeId> <name|->", tr("Set or clear a local contact name"));
        printCommand("profile [name| -]", tr("Set, show or clear your public profile name"));
        printCommand("storage-limit [totalMiB fileMiB]", tr("Show or set relay storage quotas"));
        printCommand("storage", tr("Report physical and logical storage usage"));
        printCommand("storage-local-limit [MiB]", tr("Show or set local file quota"));
        printCommand("storage-retention [days]", tr("Set local attachment retention (0 disables)"));
        printCommand("storage-clean <exported|all> <minimumAgeDays>",
                tr("Remove delivered local copies after confirmation"));
        printCommand("storage-optimize", tr("Reclaim unused SQLite pages after confirmation"));
        printCommand("storage-peer <nodeId>", tr("Query connected peer storage capacity"));
        printCommand("relay-limit [MiB]", tr("Configure transit file route limit (0 disables files)"));
        printCommand("relay-rate [KiB/s]", tr("Set file transit rate per peer (1024..16384, total twice this rate)"));
        printCommand("relay-send-rate [KiB/s]", tr("Set own relayed file send rate (1024..16384)"));
        printCommand("text-relay [on|off]",
                tr("Configure encrypted non-file-chunk transit and new offline message storage"));
        printCommand("traffic-limit [KiB/s]", tr("Limit non-file-chunk transit (0 unlimited, 128..65536)"));
        printCommand("relay-scope [all|contacts]", tr("Configure origin admission for text relay"));
        printCommand("relay-avoid <nodeId>", tr("Avoid an intermediary in routes and new offline placements"));
        printCommand("relay-allow <nodeId>", tr("Remove intermediary exclusion"));
        printCommand("relay-avoided", tr("List excluded intermediaries"));
        printCommand("file-route <nodeId> <MiB> [excludedNodeId ...]", tr("Find permitted file routes"));
        printCommand("connect <host> [port]", tr("Connect and remember the authenticated neighbor"));
        printCommand("disconnect <nodeId>", tr("Disconnect and forget automatic reconnect"));
        printCommand("routes", tr("Show known routes"));
        printCommand("discover <nodeId>", tr("Discover a route"));
        printCommand("probe <nodeId> [rank]", tr("Check a specific route (1 = primary)"));
        printCommand("session <nodeId>", tr("Find a route and establish a secure session"));
        printCommand("send <nodeId> <message>", tr("Save an encrypted message for delivery"));
        printCommand("retry <peerId> <messageId>", tr("Retry expired outgoing text"));
        printCommand("forward <peerId> <messageId> <destinationId>", tr("Forward current text"));
        printCommand("file-retry <peerId> <transferId>", tr("Retry expired file if a complete local copy exists"));
        printCommand("file-forward <peerId> <transferId> <destinationId>", tr("Forward verified local file copy"));
        printCommand("reply <nodeId> <messageId> <text>", tr("Reply to a message in this conversation"));
        printCommand("edit <nodeId> <messageId> <text>", tr("Edit your own message"));
        printCommand("delete <nodeId> <messageId> [local|both]", tr("Delete locally or revoke your own message"));
        printCommand("file-offer <nodeId> <path>", tr("Prepare and offer an encrypted file"));
        printCommand("image-offer <nodeId> <original|compressed> <path>",
                tr("Offer an original or explicitly compressed image"));
        printCommand("file-reply <nodeId> <messageId> <path>", tr("Reply with an encrypted file"));
        printCommand("file-offers [offset]", tr("List incoming and outgoing file offers"));
        printCommand("file-accept <transferId>", tr("Reserve space and accept a file offer"));
        printCommand("file-reject <transferId>", tr("Reject a file offer"));
        printCommand("file-pause <transferId>", tr("Pause accepted file transfer"));
        printCommand("file-resume <transferId>", tr("Release your pause"));
        printCommand("file-cancel <transferId>", tr("Cancel unfinished file transfer"));
        printCommand("file-progress <transferId>", tr("Show confirmed file progress"));
        printCommand("file-save <transferId> <path>", tr("Export a received verified file"));
        printCommand("file-remove <transferId>", tr("Remove local file copy or cancel active transfer, retaining history"));
        printCommand("typing <nodeId> <on|off>", tr("Send an ephemeral typing signal"));
        printCommand("typing-status <nodeId>", tr("Show current typing state"));
        printCommand("chats [limit] [offset]", tr("List conversations and unread counts"));
        printCommand("archived [limit] [offset]", tr("List archived conversations"));
        printCommand("pin <nodeId>", tr("Pin a conversation"));
        printCommand("unpin <nodeId>", tr("Unpin a conversation"));
        printCommand("archive <nodeId>", tr("Archive and unpin a conversation"));
        printCommand("unarchive <nodeId>", tr("Restore an archived conversation"));
        printCommand("history-clear <nodeId>", tr("Clear local history and file copies after confirmation"));
        printCommand("history <nodeId> [limit] [offset]", tr("Show history and mark displayed messages as read"));
        printCommand("history-search <nodeId|*> <query>", tr("Search local history without marking as read"));
        printCommand("history-search-next", tr("Continue the previous history search"));
        printCommand("profile-description <text|->", tr("Set profile description"));
        printCommand("profile-status <text|->", tr("Set short profile status"));
        printCommand("profile-avatar <path|->", tr("Import or remove profile avatar"));
        printCommand("profile-details", tr("Show local expanded profile"));
        printCommand("profile-cached <nodeId>", tr("Check cached peer profile"));
        printCommand("profile-visibility <local|contacts|public>", tr("Set expanded profile visibility"));
        printCommand("profile-fetch <nodeId>", tr("Request an authenticated peer profile"));
        printCommand("notifications [all|messages|files|previews|sound|sender on|off]",
                tr("Configure desktop notification preferences"));
        printCommand("privacy [incoming all|contacts | read on|off | typing on|off]",
                tr("Configure incoming and outgoing privacy"));
        printCommand("block <nodeId>", tr("Block new incoming messages and file offers from a peer"));
        printCommand("unblock <nodeId>", tr("Unblock a peer"));
        printCommand("blocked", tr("List blocked peers"));
        printCommand("mute <nodeId>", tr("Mute notifications for a conversation"));
        printCommand("unmute <nodeId>", tr("Unmute notifications for a conversation"));
        printCommand("history-export <nodeId> <txt|json> <path>",
                tr("Export readable unencrypted history after confirmation"));
        printCommand("read <nodeId>", tr("Mark the whole conversation as read"));
        printCommand("quit", tr("Stop Sencentra"));
    }

    private void printCommand(String command, String description) {
        System.out.printf("  %-36s %s%n", ConsoleColors.yellow(command), ConsoleColors.gray(description));
    }
}
