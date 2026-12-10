package io.github.q7nm.sencentra.gui.dialogs;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.Locale;
import java.util.concurrent.ExecutorService;

import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.gui.widgets.AvatarImages;
import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import io.github.q7nm.sencentra.gui.widgets.PeerAvatarCache;
import io.github.q7nm.sencentra.identity.NodeIdentity;

final class ContactPreview {

    private record Result(String name, boolean known, boolean shared, byte[] avatar) {
    }

    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final Entry id, name;
    private final Box root = new Box(Orientation.HORIZONTAL, 12);
    private final AvatarView picture = new AvatarView(48);
    private final Label status = label(tr("Enter a Node ID"));
    private final byte[] placeholder;
    private final PeerAvatarCache avatars = new PeerAvatarCache(96);
    private String node = "";
    private long generation, attempted = -1;
    private boolean networkPending, known, manualName, changingName;

    ContactPreview(GtkPanels.Panel panel, NodeRuntime runtime, ExecutorService worker, Entry id, Entry name) {
        this.panel = panel;
        this.runtime = runtime;
        this.worker = worker;
        this.id = id;
        this.name = name;
        byte[] empty;
        try {
            empty = AvatarImages.render(null, null, null, 96);
        } catch (Exception error) {
            empty = null;
        }
        placeholder = empty;
        picture.setImage(placeholder);
        root.append(picture.widget());
        Box labels = new Box(Orientation.VERTICAL, 3);
        labels.setHexpand(true);
        labels.setValign(Align.CENTER);
        Label title = label(tr("New contact"));
        title.addCssClass("title-2");
        labels.append(title);
        status.setHalign(Align.START);
        status.addCssClass("dim-label");
        labels.append(status);
        root.append(labels);
        id.onChanged(this::refresh);
        name.onChanged(() -> {
            if (!changingName)
                manualName = !name.getText().isBlank();
        });
    }

    Box widget() {
        return root;
    }

    String nickname() {
        return manualName ? name.getText().strip() : "";
    }

    boolean isKnown(String value) {
        return known && node.equals(value);
    }

    private void autoName(String value) {
        String text = value == null ? "" : value;
        if (manualName || name.getText().equals(text))
            return;
        changingName = true;
        try {
            name.setText(text);
        } finally {
            changingName = false;
        }
    }

    private void refresh() {
        String value = id.getText().strip().toLowerCase(Locale.ROOT);
        if (value.equals(node))
            return;
        node = value;
        long expected = ++generation;
        known = false;
        autoName("");
        showAvatar(placeholder);
        if (value.isEmpty()) {
            status.setText(tr("Enter a Node ID"));
            return;
        }
        if (!valid(value)) {
            status.setText(
                    value.equals(runtime.getNodeId()) ? tr("This is your own Node ID") : tr("Enter the complete Node ID"));
            return;
        }
        status.setText(tr("Looking for node…"));
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 400, () -> {
            if (current(expected, value))
                read(expected, value, true);
            return false;
        });
    }

    private boolean valid(String value) {
        return NodeIdentity.isCanonicalId(value) && !value.equals(runtime.getNodeId());
    }

    private boolean current(long expected, String peer) {
        return !panel.closed && expected == generation && node.equals(peer);
    }

    private void read(long expected, String peer, boolean allowNetwork) {
        try {
            worker.execute(() -> {
                try {
                    var entry = runtime.getContactService().getEntry(peer);
                    var observation = runtime.observePeerProfile(peer);
                    var profile = observation.details().orElse(null);
                    boolean found = entry.discovered() || entry.directlyConnected() || profile != null
                            || observation.avatarKnown();
                    String display = entry.displayName();
                    if (entry.nickname() != null && !entry.nickname().isBlank())
                        display = entry.nickname();
                    if (peer.equals(display))
                        display = null;
                    byte[] avatar = found ? avatars.peer(peer, display, observation) : placeholder;
                    Result result = new Result(display, found, profile != null, avatar);
                    GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                        if (current(expected, peer))
                            apply(expected, peer, result, allowNetwork);
                        return false;
                    });
                } catch (Exception error) {
                    GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                        if (current(expected, peer)) {
                            status.setText(tr("Node lookup unavailable"));
                            if (allowNetwork)
                                request(expected, peer);
                        }
                        return false;
                    });
                }
            });
        } catch (RuntimeException error) {
            if (current(expected, peer))
                status.setText(tr("Node lookup unavailable"));
        }
    }

    private void apply(long expected, String peer, Result result, boolean allowNetwork) {
        known = result.known();
        autoName(result.name());
        showAvatar(result.avatar());
        if (result.shared()) {
            status.setText(tr("Profile found"));
            if (allowNetwork)
                request(expected, peer);
        } else if (allowNetwork && attempted != expected) {
            status.setText(known ? tr("Known node · looking for profile…") : tr("Looking for node…"));
            request(expected, peer);
        } else
            status.setText(known ? tr("Known node · profile unavailable") : tr("Node not found yet"));
    }

    private void showAvatar(byte[] avatar) {
        picture.setImage(avatar);
    }

    private void request(long expected, String peer) {
        if (networkPending || attempted == expected || !current(expected, peer))
            return;
        attempted = expected;
        networkPending = true;
        try {
            worker.execute(() -> {
                try {
                    runtime.requestPeerProfile(peer).whenComplete((value, error) -> complete(expected, peer));
                } catch (RuntimeException error) {
                    complete(expected, peer);
                }
            });
        } catch (RuntimeException error) {
            complete(expected, peer);
        }
    }

    private void complete(long expected, String peer) {
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            networkPending = false;
            if (panel.closed)
                return false;
            if (current(expected, peer))
                read(expected, peer, false);
            else if (valid(node) && attempted != generation)
                read(generation, node, true);
            return false;
        });
    }
}
