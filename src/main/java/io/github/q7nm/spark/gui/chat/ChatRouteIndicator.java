package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.gui.widgets.UiUpdates;
import io.github.q7nm.spark.routing.Route;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Label;
import org.gnome.gtk.MenuButton;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.Popover;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Separator;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Read-only, asynchronous view of the selected contact's preferred cached route. */
final class ChatRouteIndicator {
    private record View(boolean direct, boolean cached, boolean nextHopConnected,
                        List<String> path, List<String> names) {}

    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final AtomicBoolean closed;
    private final AtomicBoolean dirty = new AtomicBoolean();
    private final AtomicBoolean namesDirty = new AtomicBoolean();
    private final MenuButton button = new MenuButton();
    private final Popover popover = new Popover();
    private final Label link = new Label("");
    private final Label route = new Label("");
    private final Label path = new Label("");
    private final Label note = new Label("");
    private final ScrolledWindow scroll = new ScrolledWindow();
    private String selected;
    private long generation;
    private boolean pending;
    private View last;
    private String caption = "";

    ChatRouteIndicator(NodeRuntime runtime, ExecutorService worker, AtomicBoolean closed) {
        this.runtime = runtime;
        this.worker = worker;
        this.closed = closed;
        button.setValign(Align.CENTER);
        button.addCssClass("flat");
        button.setTooltipText("Connection and route");
        Box content = new Box(Orientation.VERTICAL, 8);
        content.setMarginStart(12); content.setMarginEnd(12);
        content.setMarginTop(12); content.setMarginBottom(12);
        content.setSizeRequest(270, -1);
        Label heading = new Label("Connection details");
        heading.addCssClass("heading");
        heading.setXalign(0);
        content.append(heading);
        for (Label label : List.of(link, route, path, note)) {
            label.setWrap(true);
            label.setXalign(0);
            label.setWidthChars(28);
            label.setMaxWidthChars(36);
        }
        note.addCssClass("dim-label");
        note.addCssClass("caption");
        content.append(link);
        content.append(new Separator(Orientation.HORIZONTAL));
        content.append(route);
        scroll.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
        scroll.setPropagateNaturalHeight(true);
        scroll.setMaxContentHeight(280);
        scroll.setChild(path);
        content.append(scroll);
        content.append(note);
        popover.setChild(content);
        button.setPopover(popover);
        showLoading();
        button.setSensitive(false);
    }

    MenuButton widget() { return button; }

    void select(String peer) {
        closePopover();
        selected = peer;
        generation++;
        last = null;
        showLoading();
        invalidate(true);
        tick();
    }

    // Can be called by the application's event-dispatch thread.
    void invalidate(boolean namesChanged) {
        if (namesChanged) namesDirty.set(true);
        dirty.set(true);
    }

    // Called on the GTK thread; coalesces events without reloading chat history.
    void tick() {
        if (closed.get() || selected == null || pending || !dirty.getAndSet(false)) return;
        String peer = selected;
        long expected = generation;
        View previous = last;
        boolean reloadNames = namesDirty.getAndSet(false);
        pending = true;
        try {
            worker.execute(() -> {
                View result;
                try { result = read(peer, previous, reloadNames); }
                catch (RuntimeException failure) { result = null; }
                View view = result;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    pending = false;
                    if (!closed.get() && expected == generation) {
                        if (view == null) {
                            last = null;
                            renderUnavailable();
                        } else if (!view.equals(last)) {
                            last = view;
                            render(view);
                        }
                    }
                    return false;
                });
            });
        } catch (RejectedExecutionException failure) {
            pending = false;
            if (!closed.get()) renderUnavailable();
        }
    }

    private View read(String peer, View previous, boolean reloadNames) {
        boolean direct = runtime.isConnected(peer);
        Route preferred = runtime.getChatService().findRoute(peer).orElse(null);
        List<String> nodes = preferred != null ? preferred.path()
                : direct ? List.of(runtime.getNodeId(), peer) : List.of();
        boolean nextHop = nodes.size() > 1 && runtime.isConnected(nodes.get(1));
        List<String> names;
        if (!reloadNames && previous != null && previous.path().equals(nodes)) {
            names = previous.names();
        } else {
            List<String> labels = new ArrayList<>();
            for (int i = 0; i < nodes.size(); i++) {
                String id = nodes.get(i);
                if (i == 0) { labels.add("You"); continue; }
                String shortId = id.substring(0, Math.min(12, id.length()));
                String name;
                try { name = runtime.getPeerLabel(id); }
                catch (SQLException failure) { name = id; }
                labels.add(name == null || name.isBlank() || name.equals(id)
                        ? "Node " + shortId
                        : MessageText.singleLine(name, 64) + " (" + shortId + ")");
            }
            names = List.copyOf(labels);
        }
        return new View(direct, preferred != null, nextHop, nodes, names);
    }

    private void render(View view) {
        UiUpdates.text(link, view.direct() ? "Direct connection: established" : "Direct connection: none");
        if (view.path().isEmpty()) {
            setCaption("No route");
            UiUpdates.text(route, "No known route");
            UiUpdates.text(note, "Messages may still be queued or delivered via offline relays.");
        } else {
            int intermediaries = view.path().size() - 2;
            setCaption(!view.nextHopConnected() ? "Cached route"
                    : intermediaries == 0 ? "Direct" : "Via " + intermediaries);
            UiUpdates.text(route, (view.cached() ? "Preferred known route" : "Direct link")
                    + " · " + (intermediaries + 1) + " hop" + (intermediaries == 0 ? "" : "s"));
            UiUpdates.text(note, (view.nextHopConnected() ? "First hop connected. " : "First hop not connected. ")
                    + "Routes can change; this is not a trace of a delivered message.");
        }
        UiUpdates.text(path, String.join("\n↓\n", view.names()));
        UiUpdates.visible(scroll, !view.path().isEmpty());
    }

    private void showLoading() {
        setCaption("Checking…");
        UiUpdates.text(link, "");
        UiUpdates.text(route, "Checking connection…");
        UiUpdates.text(path, "");
        UiUpdates.text(note, "");
        UiUpdates.visible(scroll, false);
    }

    private void renderUnavailable() {
        setCaption("Unknown");
        UiUpdates.text(link, "");
        UiUpdates.text(route, "Connection information unavailable");
        UiUpdates.text(path, "");
        UiUpdates.text(note, "");
        UiUpdates.visible(scroll, false);
    }

    private void setCaption(String value) {
        if (caption.equals(value)) return;
        caption = value;
        button.setLabel(value);
    }

    void setEnabled(boolean enabled) {
        if (!enabled) closePopover();
        UiUpdates.sensitive(button, enabled);
    }

    void closePopover() { if (popover.getMapped()) popover.popdown(); }
    boolean popoverOpen() { return popover.getMapped(); }
}
