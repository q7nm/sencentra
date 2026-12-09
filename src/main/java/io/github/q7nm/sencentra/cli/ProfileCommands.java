package io.github.q7nm.sencentra.cli;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.io.BufferedReader;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.notifications.NotificationPreferences;
import io.github.q7nm.sencentra.app.profile.ProfileDetails;
import io.github.q7nm.sencentra.peer.DirectoryEntry;
import io.github.q7nm.sencentra.privacy.PrivacyService;

final class ProfileCommands {

    private final NodeRuntime runtime;
    private final BufferedReader input;
    private List<DirectoryEntry> lastDiscoveredPage = List.of();

    ProfileCommands(NodeRuntime runtime, BufferedReader input) {
        this.runtime = runtime;
        this.input = input;
    }

    void changePassword(String[] parts) throws Exception {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: password (interactive prompts only)");
        char[] current = null, next = null, confirmation = null;
        try {
            current = PasswordInput.read(input, tr("Current master password: "));
            next = PasswordInput.read(input, tr("New master password: "));
            confirmation = PasswordInput.read(input, tr("Repeat new master password: "));
            if (!Arrays.equals(next, confirmation))
                throw new IllegalArgumentException("Passwords do not match");
            try {
                runtime.changeMasterPassword(current, next);
            } catch (GeneralSecurityException exception) {
                System.out.println(ConsoleColors
                        .red(tr("Master password change refused: incorrect current password or damaged vault.")));
                return;
            }
            System.out.println(tr("Master password changed."));
        } finally {
            if (current != null)
                Arrays.fill(current, '\0');
            if (next != null)
                Arrays.fill(next, '\0');
            if (confirmation != null)
                Arrays.fill(confirmation, '\0');
        }
    }

    private static String safeProfileText(String value) {
        return value == null ? "" : value.replaceAll("[\\p{Cc}\\p{Cf}]", " ");
    }

    void editProfileStatus(String line) throws Exception {
        var service = runtime.getProfileService();
        var old = service.get();
        String status = CommandText.commandTail(line);
        service.updateText(old.description(), "-".equals(status) ? null : status, old.visibility());
        System.out.println(tr("Profile status updated."));
    }

    void editProfileAvatar(String line) throws Exception {
        var service = runtime.getProfileService();
        String path = CommandText.commandTail(line);
        if ("-".equals(path)) {
            service.clearAvatar();
            System.out.println(tr("Profile avatar removed."));
        } else {
            var profile = service.importAvatar(Path.of(path));
            System.out.println(tr("Profile avatar updated: ") + profile.avatar().length + tr(" bytes"));
        }
    }

    void showProfileDetails(String[] parts) throws Exception {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: profile-details");
        var profile = runtime.getProfileService().get();
        System.out.println(tr("Node ID: ") + runtime.getNodeId());
        System.out.println(tr("Public name: ") + safeProfileText(runtime.getProfileName()));
        System.out.println(tr("Description: ") + safeProfileText(profile.description()));
        System.out.println(tr("Status: ") + safeProfileText(profile.status()));
        System.out.println(tr("Avatar: ") + (profile.avatar() == null ? tr("none") : profile.avatar().length + tr(" bytes")));
        System.out.println(tr("Visibility: ") + profile.visibility());
    }

    void showCachedProfile(String[] parts) {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: profile-cached <nodeId>");
        System.out.println(tr("Cached profile: ")
                + (runtime.getCachedPeerProfile(parts[1]).isPresent() ? tr("available") : tr("unavailable")));
    }

    void editProfileDescription(String line) throws Exception {
        var service = runtime.getProfileService();
        var old = service.get();
        String description = CommandText.commandTail(line);
        service.updateText("-".equals(description) ? null : description, old.status(), old.visibility());
        System.out.println(tr("Profile description updated."));
    }

    void editProfileVisibility(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: profile-visibility <local|contacts|public>");
        var service = runtime.getProfileService();
        var old = service.get();
        var visibility = ProfileDetails.Visibility.valueOf(parts[1].toUpperCase(Locale.ROOT));
        service.updateText(old.description(), old.status(), visibility);
        System.out.println(tr("Profile visibility: ") + visibility);
    }

    void fetchProfile(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: profile-fetch <nodeId>");
        var found = runtime.requestPeerProfile(parts[1]).toCompletableFuture().get(35, TimeUnit.SECONDS);
        if (found.isEmpty()) {
            System.out.println(tr("Peer profile: unavailable"));
            return;
        }
        var profile = found.get();
        System.out.println(tr("Peer profile: available"));
        System.out.println(tr("  Description: ")
                + (profile.description() == null ? "" : profile.description().replaceAll("[\\p{Cc}\\p{Cf}]", " ")));
        System.out.println(
                tr("  Status: ") + (profile.status() == null ? "" : profile.status().replaceAll("[\\p{Cc}\\p{Cf}]", " ")));
        System.out.println(tr("  Avatar: ") + (profile.avatar() == null ? tr("none") : profile.avatar().length + tr(" bytes")));
        System.out.println(tr("  Revision: ") + profile.revision());
    }

    void managePrivacy(String[] parts) throws Exception {
        var p = runtime.getPrivacyPreferences();
        if (parts.length != 1) {
            if (parts.length != 3)
                throw new IllegalArgumentException(
                        "Usage: privacy [incoming all|contacts | read on|off | typing on|off]");
            var next = switch (parts[1]) {
                case "incoming" -> {
                    if (!"all".equals(parts[2]) && !"contacts".equals(parts[2]))
                        throw new IllegalArgumentException("Invalid incoming policy");
                    yield new PrivacyService.Preferences("contacts".equals(parts[2]), p.readReceipts(), p.typing());
                }
                case "read", "typing" -> {
                    if (!"on".equals(parts[2]) && !"off".equals(parts[2]))
                        throw new IllegalArgumentException("Expected on or off");
                    boolean enabled = "on".equals(parts[2]);
                    yield new PrivacyService.Preferences(p.contactsOnly(),
                            "read".equals(parts[1]) ? enabled : p.readReceipts(),
                            "typing".equals(parts[1]) ? enabled : p.typing());
                }
                default -> throw new IllegalArgumentException("Unknown privacy setting");
            };
            runtime.configurePrivacy(next);
        }
        p = runtime.getPrivacyPreferences();
        System.out.println(tr("Privacy: incoming=") + (p.contactsOnly() ? "contacts" : "all") + tr(" read=")
                + (p.readReceipts() ? tr("on") : tr("off")) + tr(" typing=") + (p.typing() ? tr("on") : tr("off")));
    }

    void blockPeer(String[] parts, boolean blocked) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: " + (blocked ? "block" : "unblock") + " <nodeId>");
        runtime.setBlocked(parts[1], blocked);
        System.out.println(blocked ? tr("Peer blocked.") : tr("Peer unblocked."));
    }

    void printBlocked(String[] parts) {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: blocked");
        System.out.println(tr("Blocked peers: ") + runtime.getBlockedPeers().size());
        runtime.getBlockedPeers().stream().sorted().forEach(System.out::println);
    }

    void manageNotifications(String[] parts) throws Exception {
        var service = runtime.getNotificationService();
        var p = service.preferences();
        if (parts.length != 1) {
            if (parts.length != 3 || !("on".equals(parts[2]) || "off".equals(parts[2])))
                throw new IllegalArgumentException(
                        "Usage: notifications [all|messages|files|previews|sound|sender on|off]");
            boolean v = "on".equals(parts[2]);
            var next = switch (parts[1]) {
                case "all" -> new NotificationPreferences(v, p.messageAlerts(), p.fileAlerts(), p.previews(), p.sound(),
                        p.sender());
                case "messages" ->
                    new NotificationPreferences(p.enabled(), v, p.fileAlerts(), p.previews(), p.sound(), p.sender());
                case "files" ->
                    new NotificationPreferences(p.enabled(), p.messageAlerts(), v, p.previews(), p.sound(), p.sender());
                case "previews" -> new NotificationPreferences(p.enabled(), p.messageAlerts(), p.fileAlerts(), v,
                        p.sound(), p.sender());
                case "sound" -> new NotificationPreferences(p.enabled(), p.messageAlerts(), p.fileAlerts(),
                        p.previews(), v, p.sender());
                case "sender" -> new NotificationPreferences(p.enabled(), p.messageAlerts(), p.fileAlerts(),
                        p.previews(), p.sound(), v);
                default -> throw new IllegalArgumentException("Unknown notification preference");
            };
            service.configure(next);
        }
        System.out.println(tr("Notifications: ") + service.preferences());
        System.out.println(tr("Muted conversations: ") + service.mutedPeers().size());
        System.out.println(tr("System notification display will be integrated with the desktop UI."));
    }

    void muteNotifications(String[] parts, boolean muted) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: " + (muted ? "mute" : "unmute") + " <nodeId>");
        runtime.getNotificationService().setMuted(parts[1], muted);
        System.out.println(tr("Conversation notifications ") + (muted ? tr("muted") : tr("enabled")) + ".");
    }

    void printDirectory(String[] parts, boolean contacts) throws Exception {
        String query = parts.length == 1 ? "" : parts[1] + (parts.length == 3 ? " " + parts[2] : "");
        printDirectoryPage(contacts, query, 0);
    }

    void searchDirectoryPage(String[] parts) throws Exception {
        if (parts.length < 2)
            throw new IllegalArgumentException("Usage: search-page <offset> [query]");
        printDirectoryPage(false, parts.length == 3 ? parts[2] : "", Integer.parseInt(parts[1]));
    }

    private void printDirectoryPage(boolean contacts, String query, int offset) throws Exception {
        if (!contacts)
            lastDiscoveredPage = List.of();
        List<DirectoryEntry> entries = contacts ? runtime.getContactService().getContacts(query, 100, offset)
                : runtime.getContactService().searchDiscovered(query, 100, offset);
        if (!contacts)
            lastDiscoveredPage = List.copyOf(entries);
        System.out.println(ConsoleColors.bold(contacts ? tr("Contacts") : tr("Discovered nodes")));
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            String status = entry.directlyConnected() ? "DIRECT" : entry.discovered() ? "KNOWN" : "UNRESOLVED";
            System.out.println((contacts ? "" : (i + 1) + ". ") + status + "  "
                    + ConsoleColors.bold(safeProfileText(entry.label())));
            if (!entry.label().equals(entry.nodeId()))
                System.out.println("        " + ConsoleColors.gray(entry.nodeId()));
            if (entry.manualHost() != null)
                System.out.println("        "
                        + ConsoleColors.gray(tr("Manual address: ") + entry.manualHost() + ":" + entry.manualPort()));
        }
        if (entries.isEmpty())
            System.out.println(ConsoleColors.gray(tr("No matching entries.")));
        if (entries.size() == 100)
            System.out.println(ConsoleColors.gray(tr("More entries may exist. Offset: ") + ((long) offset + 100)));
    }

    void addSelected(String[] parts) throws Exception {
        if (parts.length < 2)
            throw new IllegalArgumentException("Usage: add-selected <row> [nickname]");
        int index = Integer.parseInt(parts[1]) - 1;
        if (index < 0 || index >= lastDiscoveredPage.size())
            throw new IllegalArgumentException("Invalid discovered row");
        String id = lastDiscoveredPage.get(index).nodeId();
        lastDiscoveredPage = List.of();
        addContact(parts.length == 3 ? new String[] { "add", id, parts[2] } : new String[] { "add", id });
    }

    void addContact(String[] parts) throws Exception {
        if (parts.length < 2) {
            throw new IllegalArgumentException("Usage: add <nodeId> [nickname]");
        }
        runtime.getContactService().addContact(parts[1], parts.length == 3 ? parts[2] : null);
        System.out.println(ConsoleColors.green(tr("Contact saved.")));
        try {
            runtime.getContactService().resolveContact(parts[1]).get(30, TimeUnit.SECONDS);
            System.out.println(ConsoleColors.green(tr("Contact resolved. Secure session established.")));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw exception;
        } catch (Exception exception) {
            System.out.println(ConsoleColors.yellow(tr("Contact saved, but resolution failed: "))
                    + CommandText.rootMessage(exception));
            System.out.println(tr("Retry with session <nodeId> or set a manual address."));
        }
    }

    void removeContact(String[] parts) throws Exception {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: remove <nodeId>");
        }
        runtime.getContactService().removeContact(parts[1]);
        System.out.println(ConsoleColors.green(tr("Contact removed.")));
    }

    void setContactAddress(String[] parts) throws Exception {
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
            runtime.getContactService().setManualAddress(parts[1], address[0], Integer.parseInt(address[1]));
        }
        System.out.println(ConsoleColors.green(tr("Manual address updated.")));
    }

    void renamePeer(String[] parts) throws Exception {
        if (parts.length != 3) {
            throw new IllegalArgumentException("Usage: rename <nodeId> <name|->");
        }

        String nickname = parts[2].equals("-") ? null : parts[2];
        runtime.renamePeer(parts[1], nickname);

        System.out.println(nickname == null ? ConsoleColors.green(tr("Contact name cleared."))
                : ConsoleColors.green(tr("Contact renamed to ")) + nickname);
    }

    void manageProfile(String[] parts) throws Exception {
        if (parts.length == 1) {
            String profileName = runtime.getProfileName();

            System.out.println(profileName == null ? ConsoleColors.gray(tr("No public profile name is set."))
                    : tr("Public profile name: ") + ConsoleColors.bold(profileName));
            return;
        }

        if (parts.length != 2 && parts.length != 3) {
            throw new IllegalArgumentException("Usage: profile <name|->");
        }

        String profileName = parts.length == 2 ? parts[1] : parts[1] + " " + parts[2];

        if (profileName.equals("-")) {
            runtime.setProfileName(null);
            System.out.println(ConsoleColors.green(tr("Public profile name cleared.")));
            return;
        }

        runtime.setProfileName(profileName);
        System.out.println(
                ConsoleColors.green(tr("Public profile name updated.")) + tr(" It will be shared with connected peers."));
    }
}
