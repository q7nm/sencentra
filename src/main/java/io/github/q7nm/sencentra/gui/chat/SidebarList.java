package io.github.q7nm.sencentra.gui.chat;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import org.gnome.glib.GLib;
import org.gnome.gtk.Box;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.RevealerTransitionType;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Widget;

import io.github.q7nm.sencentra.gui.chat.ChatSidebar.Row;
import io.github.q7nm.sencentra.gui.widgets.ConnectionRoute;
import io.github.q7nm.sencentra.gui.widgets.GtkWidgets;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;

final class SidebarList {

    private final String mode;
    private final Box listing = new Box(Orientation.VERTICAL, 6);
    private final Box rows = new Box(Orientation.VERTICAL, 0);
    private final Label empty = new Label(tr("Loading…"));
    private final ScrolledWindow scroll = new ScrolledWindow();
    private final LinkedHashMap<String, Slot> views = new LinkedHashMap<>();
    private boolean initialized;
    private List<String> order = List.of(), pendingOrder;
    private final Set<Slot> moving = new HashSet<>();
    private boolean moveCompletionQueued;
    private Set<String> typingPeers = Set.of();

    private static final class Slot {

        final SidebarRow row;
        final Revealer wrapper = new Revealer();
        boolean retiring;
        boolean retirementQueued;

        Slot(boolean contact) {
            row = new SidebarRow(contact);
            wrapper.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
            Box spacing = new Box(Orientation.VERTICAL, 0);
            spacing.setMarginBottom(4);
            spacing.append(row.button);
            wrapper.setChild(spacing);
        }
    }

    SidebarList(String mode) {
        this.mode = mode;
        listing.setMarginStart(8);
        listing.setMarginEnd(8);
        empty.addCssClass("dim-label");
        empty.setWrap(true);
        empty.setMarginTop(32);
        empty.setMarginBottom(24);
        listing.append(rows);
        listing.append(empty);
        GtkWidgets.configureVerticalScroll(scroll);
        scroll.setVexpand(true);
        scroll.setHexpand(true);
        scroll.setChild(listing);
        rows.onUnmap(this::scheduleMoveCompletion);
    }

    ScrolledWindow widget() {
        return scroll;
    }

    boolean nearBottom() {
        var value = scroll.getVadjustment();
        return scroll.getMapped() && value.getPageSize() > 0
                && value.getUpper() - value.getPageSize() - value.getValue() <= 160;
    }

    void onScroll(Runnable callback) {
        scroll.getVadjustment().onNotify("value", _ -> callback.run());
    }

    void resetScroll() {
        var value = scroll.getVadjustment();
        value.setValue(value.getLower());
    }

    void prepend(Widget widget) {
        listing.prepend(widget);
    }

    void setActionsEnabled(boolean enabled) {
        for (Slot slot : views.values())
            UiUpdates.sensitive(slot.row.button, enabled && !slot.retiring);
    }

    void select(String peer) {
        for (var entry : views.entrySet()) {
            UiUpdates.css(entry.getValue().row.button, "sencentra-selected", Objects.equals(peer, entry.getKey()));
        }
    }

    void updateConnections(Map<String, ConnectionRoute> states) {
        for (var entry : views.entrySet()) {
            Slot slot = entry.getValue();
            if (!slot.retiring)
                slot.row.connection(states.get(entry.getKey()));
        }
    }

    void updateTyping(Set<String> peers) {
        if ("CONTACTS".equals(mode) || typingPeers.equals(peers))
            return;
        typingPeers = peers;
        for (var entry : views.entrySet()) {
            Slot slot = entry.getValue();
            if (!slot.retiring)
                slot.row.setTyping(peers.contains(entry.getKey()));
        }
    }

    private void retire(String id, Slot slot) {
        if (slot.retiring)
            return;
        if (!rows.getMapped()) {
            rows.remove(slot.wrapper);
            views.remove(id);
            return;
        }
        slot.retiring = true;
        UiUpdates.sensitive(slot.row.button, false);
        UiUpdates.reveal(slot.wrapper, false);
        scheduleRetirement(id, slot);
    }

    private void scheduleRetirement(String id, Slot slot) {
        if (!slot.retiring || slot.retirementQueued)
            return;
        slot.retirementQueued = true;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            slot.retirementQueued = false;
            if (slot.retiring && views.get(id) == slot && !slot.wrapper.getRevealChild()
                    && (!slot.wrapper.getMapped() || !slot.wrapper.getChildRevealed())) {
                views.remove(id);
                if (Objects.equals(slot.wrapper.getParent(), rows))
                    rows.remove(slot.wrapper);
            }
            return false;
        });
    }

    private void beginMove(List<String> target) {
        pendingOrder = target;
        var working = new ArrayList<>(order);
        var added = new ArrayList<Slot>();
        for (int i = 0; i < target.size(); i++) {
            String id = target.get(i);
            if (id.equals(working.get(i)))
                continue;
            working.remove(id);
            working.add(i, id);
            Slot slot = Objects.requireNonNull(views.get(id));
            if (moving.add(slot))
                added.add(slot);
        }
        for (Slot slot : added)
            UiUpdates.reveal(slot.wrapper, false);
        scheduleMoveCompletion();
    }

    private void scheduleMoveCompletion() {
        if (pendingOrder == null || moveCompletionQueued)
            return;
        if (rows.getMapped()
                && moving.stream().anyMatch(slot -> slot.wrapper.getRevealChild() || slot.wrapper.getChildRevealed()))
            return;
        moveCompletionQueued = true;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            moveCompletionQueued = false;
            if (pendingOrder != null && (!rows.getMapped() || moving.stream()
                    .noneMatch(slot -> slot.wrapper.getRevealChild() || slot.wrapper.getChildRevealed())))
                finishMove();
            return false;
        });
    }

    private void finishMove() {
        List<String> target = pendingOrder;
        if (target == null)
            return;
        pendingOrder = null;
        List<Slot> reveal = List.copyOf(moving);
        moving.clear();
        Widget previous = null;
        for (String id : target) {
            Slot slot = views.get(id);
            if (slot == null || slot.retiring)
                continue;
            if (!Objects.equals(slot.wrapper.getPrevSibling(), previous))
                rows.reorderChildAfter(slot.wrapper, previous);
            previous = slot.wrapper;
        }
        order = target;
        for (Slot slot : reveal)
            if (!slot.retiring)
                UiUpdates.reveal(slot.wrapper, true);
    }

    void render(List<Row> data, String selected, Consumer<Row> action, boolean enabled, boolean animateReorder) {
        List<String> target = data.stream().map(row -> Objects.requireNonNull(row).peerId()).toList();
        var ids = new HashSet<>(target);
        boolean animate = animateReorder && initialized && rows.getMapped() && !"CONTACTS".equals(mode)
                && order.size() == target.size() && views.size() == target.size() && ids.equals(new HashSet<>(order))
                && views.values().stream().noneMatch(slot -> slot.retiring)
                && (pendingOrder != null || !order.equals(target));
        if (!animate)
            finishMove();
        for (String id : new ArrayList<>(views.keySet())) {
            if (!ids.contains(id))
                retire(id, Objects.requireNonNull(views.get(id)));
        }
        Widget previous = null;
        for (Row row : data) {
            Slot slot = views.get(row.peerId());
            if (slot == null) {
                slot = new Slot("CONTACTS".equals(mode));
                views.put(row.peerId(), slot);
                Slot created = slot;
                String id = row.peerId();
                slot.wrapper.onNotify("child-revealed", _ -> {
                    scheduleMoveCompletion();
                    scheduleRetirement(id, created);
                });
                slot.wrapper.onUnmap(() -> scheduleRetirement(id, created));
                if (!initialized || !rows.getMapped()) {
                    slot.wrapper.setTransitionType(RevealerTransitionType.NONE);
                    UiUpdates.reveal(slot.wrapper, true);
                    slot.wrapper.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
                }
                rows.insertChildAfter(slot.wrapper, previous);
            }
            slot.retiring = false;
            slot.row.setTyping(typingPeers.contains(row.peerId()));
            slot.row.update(row, action);
            UiUpdates.sensitive(slot.row.button, enabled);
            if (!animate) {
                if (!Objects.equals(slot.wrapper.getPrevSibling(), previous))
                    rows.reorderChildAfter(slot.wrapper, previous);
                previous = slot.wrapper;
                UiUpdates.reveal(slot.wrapper, true);
            }
        }
        if (animate)
            beginMove(target);
        else
            order = target;
        select(selected);
        empty.setText(switch (mode) {
            case "CONTACTS" -> tr("No matching contacts");
            case "ARCHIVE" -> tr("No archived conversations");
            default -> tr("No conversations yet");
        });
        UiUpdates.visible(empty, data.isEmpty());
        initialized = true;
    }
}
