package io.github.q7nm.sencentra.gui.dialogs;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.gnome.glib.GLib;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Widget;

import io.github.q7nm.sencentra.app.AppEvent;
import io.github.q7nm.sencentra.app.NetworkEndpoint;
import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.profile.ProfileDetails;
import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import io.github.q7nm.sencentra.gui.widgets.ConnectionRoute;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.gui.widgets.PeerAvatarCache;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;

final class ConnectionRouteSection {

    record Participant(String id, String name, String role, byte[] avatar, ProfileDetails self,
            NetworkEndpoint connectedEndpoint, List<NetworkEndpoint> knownEndpoints) {

        @Override
        public boolean equals(Object other) {
            return other instanceof Participant p && id.equals(p.id) && name.equals(p.name) && role.equals(p.role)
                    && Arrays.equals(avatar, p.avatar) && Objects.equals(self, p.self)
                    && Objects.equals(connectedEndpoint, p.connectedEndpoint)
                    && Objects.equals(knownEndpoints, p.knownEndpoints);
        }

        @Override
        public int hashCode() {
            return Objects.hash(id, name, role, Arrays.hashCode(avatar), self, connectedEndpoint, knownEndpoints);
        }
    }

    private record View(ConnectionRoute route, List<Participant> people) {
    }

    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final String peer;
    private final Box people = new Box(Orientation.VERTICAL, 4);
    private final Label state = label(tr("Checking…")), note = label("");
    private final PeerAvatarCache images = new PeerAvatarCache(80);
    private View last;
    private final Map<String, ParticipantRow> participantRows = new LinkedHashMap<>();
    private final AtomicBoolean dirty = new AtomicBoolean(true);
    private final AtomicBoolean labelsDirty = new AtomicBoolean(true);
    private final AtomicBoolean addressesDirty = new AtomicBoolean(true);
    private boolean pending;
    private final BooleanSupplier visible;
    private final Consumer<Participant> openProfile;

    ConnectionRouteSection(GtkPanels.Panel panel, NodeRuntime runtime, ExecutorService worker, String peer, Box card,
            BooleanSupplier visible, Consumer<Participant> openProfile) {
        this.panel = panel;
        this.runtime = runtime;
        this.worker = worker;
        this.peer = peer;
        this.visible = visible;
        this.openProfile = openProfile;
        state.addCssClass("heading");
        note.addCssClass("dim-label");
        note.addCssClass("caption");
        Box summary = new Box(Orientation.VERTICAL, 4);
        summary.append(state);
        summary.append(note);
        FormFields.append(card, summary);
        FormFields.append(card, people);
        people.setVisible(false);
    }

    void start() {
        Runnable unsubscribe = runtime.subscribe(event -> {
            if (event instanceof AppEvent.ProfileChanged || event instanceof AppEvent.DirectoryChanged) {
                labelsDirty.set(true);
                if (event instanceof AppEvent.DirectoryChanged)
                    addressesDirty.set(true);
                dirty.set(true);
            } else if (event instanceof AppEvent.RoutesChanged || event instanceof AppEvent.NetworkChanged) {
                if (event instanceof AppEvent.NetworkChanged)
                    addressesDirty.set(true);
                dirty.set(true);
            }
        });
        refresh();
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 1000, () -> {
            if (panel.closed) {
                unsubscribe.run();
                return false;
            }
            refresh();
            return true;
        });
    }

    void reopen() {
        addressesDirty.set(true);
        dirty.set(true);
        refresh();
    }

    void refresh() {
        if (panel.closed || !visible.getAsBoolean() || pending || panel.busy || !dirty.getAndSet(false))
            return;
        pending = true;
        View previous = last;
        boolean reloadLabels = labelsDirty.getAndSet(false);
        boolean reloadAddresses = addressesDirty.getAndSet(false);
        try {
            worker.execute(() -> {
                View result;
                try {
                    result = read(previous, reloadLabels, reloadAddresses);
                } catch (Exception failure) {
                    result = null;
                }
                View next = result;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    pending = false;
                    if (!panel.closed && visible.getAsBoolean()) {
                        if (next == null) {
                            last = null;
                            renderPeople(List.of());
                            UiUpdates.text(state, tr("Connection unknown"));
                            UiUpdates.css(state, "success", false);
                            UiUpdates.css(state, "warning", false);
                            UiUpdates.css(state, "error", false);
                            UiUpdates.text(note, tr("Could not read the route."));
                        } else if (!next.equals(last)) {
                            last = next;
                            render(next);
                        }
                    } else if (!panel.closed) {
                        if (reloadLabels)
                            labelsDirty.set(true);
                        if (reloadAddresses)
                            addressesDirty.set(true);
                        dirty.set(true);
                    }
                    return false;
                });
            });
        } catch (RejectedExecutionException failure) {
            pending = false;
            dirty.set(true);
            if (reloadLabels)
                labelsDirty.set(true);
            if (reloadAddresses)
                addressesDirty.set(true);
        }
    }

    private View read(View previous, boolean reloadLabels, boolean reloadAddresses) throws Exception {
        ConnectionRoute route = ConnectionRoute.read(runtime, peer);
        Map<String, Participant> priorById = new LinkedHashMap<>();
        if (previous != null)
            for (Participant participant : previous.people())
                priorById.put(participant.id(), participant);
        List<Participant> rows = new ArrayList<>();
        for (int i = 0; i < route.path().size(); i++) {
            String id = route.path().get(i);
            String role = i == 0 ? "You" : i == route.path().size() - 1 ? "Recipient" : "Relay " + i;
            Participant prior = priorById.get(id);
            String name;
            ProfileDetails self = null;
            byte[] avatar;
            if (prior != null && !reloadLabels) {
                name = prior.name();
                self = prior.self();
                avatar = prior.avatar();
            } else if (i == 0) {
                name = runtime.getProfileName();
                if (name == null || name.isBlank())
                    name = tr("Your profile");
                self = runtime.getProfileService().get();
                avatar = images.self(runtime, id, name);
            } else {
                name = runtime.getPeerLabel(id);
                if (name == null || name.isBlank() || name.equals(id))
                    name = tr("Node ") + id.substring(0, 12);
                avatar = images.peer(runtime, id, name);
            }
            List<NetworkEndpoint> known;
            if (prior != null && !reloadAddresses && prior.knownEndpoints() != null)
                known = prior.knownEndpoints();
            else {
                try {
                    known = runtime.getKnownEndpoints(id);
                } catch (SQLException failure) {
                    known = null;
                }
            }
            NetworkEndpoint connected = i == 1 && route.kind() != ConnectionRoute.Kind.NONE
                    ? runtime.getConnectedEndpoint(id).orElse(null)
                    : null;
            rows.add(new Participant(id, name, role, avatar, self, connected, known));
        }
        return new View(route, List.copyOf(rows));
    }

    private static String addressPreview(Participant person) {
        if (person.connectedEndpoint() != null)
            return "TCP · " + person.connectedEndpoint().display();
        List<NetworkEndpoint> known = person.knownEndpoints();
        if (known == null)
            return tr("Address information unavailable");
        if (known.isEmpty())
            return tr("No known address");
        String prefix = "You".equals(person.role()) ? tr("Advertised · ") : tr("Known · ");
        return prefix + known.getFirst().display() + (known.size() > 1 ? " (+" + (known.size() - 1) + ")" : "");
    }

    private void render(View view) {
        view.route().apply(state);
        UiUpdates.text(note, view.route().explanation());
        renderPeople(view.people());
    }

    private void renderPeople(List<Participant> participants) {
        var ids = new HashSet<String>();
        for (Participant participant : participants)
            ids.add(participant.id());
        var iterator = participantRows.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (!ids.contains(entry.getKey())) {
                people.remove(entry.getValue().button);
                iterator.remove();
            }
        }
        Widget previous = null;
        for (Participant participant : participants) {
            ParticipantRow row = participantRows.get(participant.id());
            if (row == null) {
                row = new ParticipantRow();
                participantRows.put(participant.id(), row);
                people.insertChildAfter(row.button, previous);
            } else if (!Objects.equals(row.button.getPrevSibling(), previous)) {
                people.reorderChildAfter(row.button, previous);
            }
            row.update(participant);
            previous = row.button;
        }
        UiUpdates.visible(people, !participants.isEmpty());
    }

    private final class ParticipantRow {

        final Button button = new Button();
        final AvatarView avatar = new AvatarView(40);
        final Label name = label(""), role = label(""), address = label("");
        private Participant current;

        ParticipantRow() {
            button.addCssClass("flat");
            Box row = new Box(Orientation.HORIZONTAL, 10);
            row.append(avatar.widget());
            Box labels = new Box(Orientation.VERTICAL, 3);
            labels.setHexpand(true);
            name.addCssClass("heading");
            role.addCssClass("caption");
            role.addCssClass("dim-label");
            address.addCssClass("caption");
            address.addCssClass("dim-label");
            labels.append(name);
            labels.append(role);
            labels.append(address);
            row.append(labels);
            row.append(SencentraIcons.create(SencentraIcons.Kind.RIGHT));
            button.setChild(row);
            button.onClicked(() -> {
                if (current != null && !panel.closed && !panel.busy && visible.getAsBoolean())
                    openProfile.accept(current);
            });
        }

        void update(Participant next) {
            if (next.equals(current))
                return;
            if (current == null || !Arrays.equals(current.avatar(), next.avatar()))
                avatar.setImage(next.avatar());
            UiUpdates.text(name, next.name());
            UiUpdates.text(role, next.role() + " · " + next.id().substring(0, 12));
            UiUpdates.text(address, addressPreview(next));
            current = next;
        }
    }
}
