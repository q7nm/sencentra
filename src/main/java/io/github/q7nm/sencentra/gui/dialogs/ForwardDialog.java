package io.github.q7nm.sencentra.gui.dialogs;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.clear;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;

import org.gnome.glib.GLib;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.ScrolledWindow;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.gui.widgets.GtkWidgets;
import io.github.q7nm.sencentra.gui.widgets.PeerAvatarCache;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.peer.DirectoryEntry;

final class ForwardDialog {

    private static final int BATCH = 50;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final ConversationMessage message;
    private final Runnable changed;
    private final Entry query = FormFields.input("", tr("Search contacts"), 256);
    private final Box results = new Box(Orientation.VERTICAL, 4);
    private final Label status = label("");
    private final ScrolledWindow scroll = GtkWidgets.scroll(results);
    private final Set<String> seen = new HashSet<>();
    private final PeerAvatarCache avatars = new PeerAvatarCache(80);

    private record Recipient(DirectoryEntry entry, byte[] avatar) {
    }

    private long generation;
    private int offset;
    private boolean ready, more, loading, prefetch;

    ForwardDialog(GtkPanels.Panel panel, NodeRuntime runtime, ExecutorService worker, ConversationMessage message,
            Runnable changed) {
        this.panel = panel;
        this.runtime = runtime;
        this.worker = worker;
        this.message = message;
        this.changed = changed;
    }

    void show() {
        Label heading = label(tr("Forward message"));
        heading.addCssClass("title-2");
        panel.body.append(heading);
        Label intro = label(tr("Choose a saved contact. A new encrypted copy will be sent."));
        intro.addCssClass("dim-label");
        panel.body.append(intro);
        panel.body.append(query);
        scroll.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
        scroll.setMinContentHeight(panel.dialog == null ? 300 : 180);
        scroll.setVexpand(true);
        panel.body.append(scroll);
        status.addCssClass("dim-label");
        panel.body.append(status);
        var adjustment = scroll.getVadjustment();
        adjustment.onNotify("value", _ -> schedule());
        adjustment.onNotify("upper", _ -> schedule());
        adjustment.onNotify("page-size", _ -> schedule());
        query.onChanged(this::restart);
        restart();
        if (panel.dialog == null)
            query.grabFocus();
    }

    private void restart() {
        long expected = ++generation;
        ready = false;
        more = false;
        offset = 0;
        seen.clear();
        clear(results);
        UiUpdates.text(status, tr("Searching…"));
        UiUpdates.visible(status, true);
        scroll.getVadjustment().setValue(0);
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 250, () -> {
            if (!panel.closed && expected == generation) {
                ready = true;
                more = true;
                load();
            }
            return false;
        });
    }

    private void schedule() {
        if (panel.closed || prefetch)
            return;
        prefetch = true;
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 60, () -> {
            prefetch = false;
            var adj = scroll.getVadjustment();
            if (seen.isEmpty() || adj.getUpper() - adj.getPageSize() - adj.getValue() < 160)
                load();
            return false;
        });
    }

    private void load() {
        if (panel.closed || panel.busy || loading || !ready || !more)
            return;
        loading = true;
        long expected = generation;
        String text = query.getText().strip();
        int start = offset;
        try {
            worker.execute(() -> {
                List<Recipient> entries = null;
                try {
                    entries = new ArrayList<>();
                    for (var entry : runtime.getContactService().getContacts(text, BATCH + 1, start)) {
                        byte[] image = avatars.peer(runtime, entry.nodeId(), entry.label());
                        if (image == null)
                            image = avatars.render(entry.nodeId(), entry.label(), null);
                        entries.add(new Recipient(entry, image));
                    }
                } catch (Exception _) {
                    entries = null;
                }
                List<Recipient> batch = entries;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    finish(expected, start, batch);
                    return false;
                });
            });
        } catch (RuntimeException error) {
            finish(expected, start, null);
        }
    }

    private void finish(long expected, int start, List<Recipient> entries) {
        loading = false;
        if (panel.closed)
            return;
        if (expected != generation) {
            load();
            return;
        }
        if (entries == null) {
            more = false;
            UiUpdates.text(status, tr("Search unavailable. Change the query to retry."));
            UiUpdates.visible(status, true);
            return;
        }
        int count = Math.min(BATCH, entries.size());
        offset = start + count;
        more = entries.size() > BATCH;
        for (var recipient : entries.subList(0, count))
            if (seen.add(recipient.entry().nodeId()))
                add(recipient, expected);
        UiUpdates.text(status, seen.isEmpty() ? tr("No contacts.") : "");
        UiUpdates.visible(status, seen.isEmpty());
        schedule();
    }

    private void add(Recipient result, long expected) {
        DirectoryEntry recipient = result.entry();
        Button button = new Button();
        button.addCssClass("flat");
        Box row = new Box(Orientation.HORIZONTAL, 10);
        AvatarView avatar = new AvatarView(40);
        avatar.setImage(result.avatar());
        row.append(avatar.widget());
        Box details = new Box(Orientation.VERTICAL, 3);
        details.setHexpand(true);
        Label name = label(recipient.label());
        name.addCssClass("heading");
        details.append(name);
        Label id = label(recipient.nodeId().substring(0, 12));
        id.addCssClass("dim-label");
        details.append(id);
        row.append(details);
        row.append(SencentraIcons.create(SencentraIcons.Kind.RIGHT));
        button.setChild(row);
        button.onClicked(() -> {
            if (panel.closed || panel.busy || expected != generation)
                return;
            panel.stage(
                    () -> message.attachment() == null
                            ? runtime.getChatService().forwardText(message.peerId(), message.messageId(),
                                    recipient.nodeId())
                            : runtime.getFileOperations()
                                    .forward(message.peerId(), message.messageId(), recipient.nodeId()).completion(),
                    sentId -> {
                        changed.run();
                        panel.close();
                    });
        });
        results.append(button);
    }
}
