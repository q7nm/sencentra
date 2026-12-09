package io.github.q7nm.sencentra.gui.dialogs;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.confirm;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.confirmDestructive;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.concurrent.ExecutorService;

import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.peer.DirectoryEntry;
import io.github.q7nm.sencentra.storage.messaging.MessageRows.ConversationState;

final class ChatSettingsDialog {

    private record View(DirectoryEntry entry, boolean blocked, boolean muted, ConversationState state) {
    }

    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final String peer;
    private final Runnable changed;
    private RemoteProfileView remote;

    ChatSettingsDialog(GtkPanels.Panel panel, NodeRuntime runtime, ExecutorService worker, String peer,
            Runnable changed) {
        this.panel = panel;
        this.runtime = runtime;
        this.worker = worker;
        this.peer = peer;
        this.changed = changed;
    }

    void show() {
        panel.nativeDialog().setContentWidth(480);
        panel.nativeDialog().setContentHeight(640);
        panel.body.setMarginStart(16);
        panel.body.setMarginEnd(16);
        panel.body.setSpacing(12);
        panel.present();
        panel.read(() -> new View(runtime.getContactService().getEntry(peer), runtime.getBlockedPeers().contains(peer),
                runtime.getNotificationService().mutedPeers().contains(peer),
                runtime.getChatService().conversationState(peer)), this::build);
    }

    private void build(View view) {
        DirectoryEntry entry = view.entry();
        remote = new RemoteProfileView(peer, entry.label());
        panel.body.append(remote.widget());
        remote.refresh(runtime, worker, this::profileVisible);
        Box identity = section(tr("Identity"));
        FormFields.append(identity, ProfileIdentityView.nodeIdRow(peer));
        ChatSettingsNavigation navigation = new ChatSettingsNavigation(panel, runtime, worker, peer);
        Box routeCard = section(tr("Connection"));
        action(routeCard, SencentraIcons.Kind.RELAY, tr("Connection route"), false, navigation::openRoute);

        Box contact = section(tr("Contact"));
        Entry nickname = FormFields.entry(contact, tr("Local nickname"), entry.nickname(), tr("Optional nickname"), 64);
        Box network = section(tr("Manual connection"));
        Entry host = FormFields.entry(network, tr("Manual address"), entry.manualHost(), tr("Automatic if empty"), 255);
        Entry port = FormFields.entry(network, tr("TCP port"),
                entry.manualPort() == null ? "" : entry.manualPort().toString(),
                Integer.toString(NetworkLimits.DEFAULT_PORT), 5);
        Button save = Button.withLabel(entry.contact() ? tr("Save contact") : tr("Add contact"));
        save.addCssClass("suggested-action");
        save.setHalign(Align.END);
        save.onClicked(() -> save(nickname, host, port));
        panel.body.append(save);

        Box conversation = section(tr("Conversation"));
        action(conversation, SencentraIcons.Kind.BELL, view.muted() ? tr("Unmute notifications") : tr("Mute notifications"),
                false, () -> panel.run(() -> {
                    runtime.getNotificationService().setMuted(peer, !view.muted());
                    return null;
                }, _ -> done()));
        action(conversation, SencentraIcons.Kind.PIN,
                view.state() == ConversationState.PINNED ? tr("Unpin chat") : tr("Pin chat"), false,
                () -> panel.stage(() -> runtime.getChatService().setConversationState(peer,
                        view.state() == ConversationState.PINNED ? ConversationState.NORMAL : ConversationState.PINNED),
                        _ -> done()));
        action(conversation, SencentraIcons.Kind.ARCHIVE,
                view.state() == ConversationState.ARCHIVED ? tr("Unarchive chat") : tr("Archive chat"), false,
                () -> panel.stage(() -> runtime.getChatService().setConversationState(peer,
                        view.state() == ConversationState.ARCHIVED ? ConversationState.NORMAL
                                : ConversationState.ARCHIVED),
                        _ -> done()));

        Box danger = section(tr("Privacy and history"));
        action(danger, SencentraIcons.Kind.PRIVACY, view.blocked() ? tr("Unblock") : tr("Block…"), false,
                () -> ask(view.blocked() ? tr("Unblock this peer?") : tr("Block messages from this peer?"),
                        view.blocked() ? tr("Unblock") : tr("Block"), false, () -> panel.run(() -> {
                            runtime.setBlocked(peer, !view.blocked());
                            return null;
                        }, _ -> done())));
        if (entry.contact())
            action(danger, SencentraIcons.Kind.CONTACTS, tr("Remove contact…"), true,
                    () -> ask(tr("Remove contact? History is retained."), tr("Remove"), true, () -> panel.run(() -> {
                        runtime.getContactService().removeContact(peer);
                        return null;
                    }, _ -> done())));
        action(danger, SencentraIcons.Kind.TRASH, tr("Clear local history…"), true,
                () -> ask(tr("Permanently clear local history? This cannot be undone."), tr("Clear history"), true,
                        () -> panel.stage(() -> runtime.getChatService().clearHistory(peer, true), _ -> done())));
        if (!view.blocked())
            remote.request(runtime, worker, this::profileVisible);
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 3000, () -> {
            if (panel.closed)
                return false;
            remote.refresh(runtime, worker, this::profileVisible);
            return true;
        });
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 15000, () -> {
            if (panel.closed)
                return false;
            remote.request(runtime, worker, this::profileVisible);
            return true;
        });
    }

    private Box section(String name) {
        Label title = label(name);
        title.addCssClass("heading");
        panel.body.append(title);
        Box card = FormFields.card();
        panel.body.append(card);
        return card;
    }

    private void action(Box card, SencentraIcons.Kind icon, String title, boolean destructive, Runnable operation) {
        Button button = new Button();
        button.addCssClass("flat");
        if (destructive)
            button.addCssClass("destructive-action");
        Box line = new Box(Orientation.HORIZONTAL, 10);
        line.append(SencentraIcons.create(icon));
        Label name = label(title);
        name.setHexpand(true);
        line.append(name);
        line.append(SencentraIcons.create(SencentraIcons.Kind.RIGHT));
        button.setChild(line);
        button.onClicked(() -> {
            if (!panel.closed && !panel.busy)
                operation.run();
        });
        FormFields.append(card, button);
    }

    private void save(Entry nickname, Entry host, Entry port) {
        if (panel.closed || panel.busy)
            return;
        String n = nickname.getText(), h = host.getText().strip(), p = port.getText().strip();
        Integer number;
        try {
            number = h.isEmpty() ? null : p.isEmpty() ? NetworkLimits.DEFAULT_PORT : Integer.valueOf(p);
            if (h.isEmpty() && !p.isEmpty() || number != null && (number < 1 || number > 65535)
                    || h.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c)))
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException error) {
            panel.status.setText(tr("Invalid address or port."));
            return;
        }
        panel.run(() -> {
            var service = runtime.getContactService();
            if (service.getEntry(peer).contact())
                service.renameContact(peer, n);
            else
                service.addContact(peer, n);
            service.setManualAddress(peer, h.isEmpty() ? null : h, number);
            if (!runtime.getBlockedPeers().contains(peer)) {
                try {
                    service.resolveContact(peer);
                } catch (RuntimeException _) {
                }
            }
            return null;
        }, _ -> done());
    }

    private void ask(String prompt, String accept, boolean destructive, Runnable action) {
        if (panel.closed || panel.busy)
            return;
        Runnable confirmed = () -> {
            if (!panel.closed && !panel.busy)
                action.run();
        };
        if (destructive)
            confirmDestructive(panel.window, prompt, accept, confirmed);
        else
            confirm(panel.window, prompt, accept, confirmed);
    }

    private void done() {
        changed.run();
        panel.close();
    }

    private boolean profileVisible() {
        if (panel.closed || panel.busy)
            return false;
        var page = panel.chatPages.getVisiblePage();
        return page != null && "settings".equals(page.getTag());
    }
}
