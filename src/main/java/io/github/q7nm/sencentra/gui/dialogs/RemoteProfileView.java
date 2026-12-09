package io.github.q7nm.sencentra.gui.dialogs;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;

import org.gnome.glib.GLib;
import org.gnome.gtk.Box;
import org.gnome.gtk.Label;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.profile.ProfileCache;
import io.github.q7nm.sencentra.app.profile.ProfileDetails;
import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import io.github.q7nm.sencentra.gui.widgets.PeerAvatarCache;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;

final class RemoteProfileView {

    private final String peer, name;
    private final Box root;
    private final AvatarView avatar;
    private final PeerAvatarCache images = new PeerAvatarCache(128);
    private final Label status = label(""), description = label(""),
            unavailable = label(tr("No shared profile available."));

    private record Snapshot(ProfileCache.Observation observation, byte[] image) {
    }

    private ProfileCache.Observation last;
    private boolean reading, readAgain, requesting;

    RemoteProfileView(String peer, String name) {
        this.peer = peer;
        this.name = name;
        avatar = new AvatarView(72);
        status.addCssClass("dim-label");
        unavailable.addCssClass("dim-label");
        root = ProfileIdentityView.header(avatar, name, status, description, unavailable);
        status.setVisible(false);
        description.setVisible(false);
    }

    Box widget() {
        return root;
    }

    void showAvatar(byte[] image) {
        avatar.setImage(image);
    }

    void refresh(NodeRuntime runtime, ExecutorService worker, BooleanSupplier current) {
        if (!current.getAsBoolean())
            return;
        if (reading) {
            readAgain = true;
            return;
        }
        reading = true;
        try {
            worker.execute(() -> {
                Snapshot loaded = null;
                try {
                    var observation = runtime.observePeerProfile(peer);
                    loaded = new Snapshot(observation, images.peer(peer, name, observation));
                } catch (RuntimeException _) {
                }
                Snapshot snapshot = loaded;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    reading = false;
                    boolean again = readAgain;
                    readAgain = false;
                    if (current.getAsBoolean()) {
                        if (snapshot != null)
                            apply(snapshot);
                        if (again)
                            refresh(runtime, worker, current);
                    }
                    return false;
                });
            });
        } catch (RuntimeException failure) {
            reading = false;
            readAgain = false;
        }
    }

    void request(NodeRuntime runtime, ExecutorService worker, BooleanSupplier current) {
        if (requesting || !current.getAsBoolean())
            return;
        requesting = true;
        try {
            worker.execute(() -> {
                try {
                    if (runtime.getBlockedPeers().contains(peer)) {
                        requestFinished(runtime, worker, current);
                        return;
                    }
                    runtime.requestPeerProfile(peer)
                            .whenComplete((result, error) -> requestFinished(runtime, worker, current));
                } catch (RuntimeException failure) {
                    requestFinished(runtime, worker, current);
                }
            });
        } catch (RuntimeException failure) {
            requesting = false;
        }
    }

    private void requestFinished(NodeRuntime runtime, ExecutorService worker, BooleanSupplier current) {
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            requesting = false;
            refresh(runtime, worker, current);
            return false;
        });
    }

    private void apply(Snapshot snapshot) {
        ProfileCache.Observation observation = snapshot.observation();
        if (observation.equals(last))
            return;
        last = observation;
        avatar.setImage(snapshot.image());
        ProfileDetails details = observation.details().orElse(null);
        if (details == null && !observation.withdrawn())
            return;
        unavailable.setVisible(details == null);
        show(status, details == null ? null : details.status());
        show(description, details == null ? null : details.description());
    }

    private static void show(Label label, String value) {
        UiUpdates.text(label, value == null ? "" : value);
        UiUpdates.visible(label, value != null && !value.isBlank());
    }
}
