package io.github.q7nm.sencentra.gui.chat;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.gui.widgets.ConnectionRoute;
import org.gnome.glib.GLib;
import org.gnome.gtk.Label;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One bounded, asynchronous route snapshot for the chat header and visible
 * sidebar page.
 */
final class ChatRouteIndicator {
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final AtomicBoolean closed;
    private final Label label;
    private final ChatSidebar sidebar;
    private final AtomicBoolean dirty = new AtomicBoolean();
    private String selected;
    private List<String> visiblePeers = List.of();
    private Map<String, ConnectionRoute> states = Map.of();
    private long generation;
    private boolean pending;

    ChatRouteIndicator(NodeRuntime runtime, ExecutorService worker, AtomicBoolean closed, Label label,
            ChatSidebar sidebar) {
        this.runtime = runtime;
        this.worker = worker;
        this.closed = closed;
        this.label = label;
        this.sidebar = sidebar;
    }

    void select(String peer) {
        if (!Objects.equals(selected, peer)) {
            selected = peer;
            generation++;
            invalidate();
        }
        render();
        tick();
    }

    void visiblePeers(List<String> peers) {
        List<String> next = List.copyOf(peers);
        if (!visiblePeers.equals(next)) {
            visiblePeers = next;
            generation++;
            invalidate();
        }
        // New/reused rows may have just been rendered by a directory refresh.
        render();
        tick();
    }

    void invalidate() {
        dirty.set(true);
    }

    void tick() {
        if (closed.get() || pending || !dirty.getAndSet(false))
            return;
        var ids = new LinkedHashSet<>(visiblePeers);
        if (selected != null)
            ids.add(selected);
        if (ids.isEmpty()) {
            states = Map.of();
            return;
        }
        long expected = generation;
        pending = true;
        try {
            worker.execute(() -> {
                Map<String, ConnectionRoute> result = new LinkedHashMap<>();
                for (String id : ids) {
                    if (closed.get())
                        break;
                    try {
                        result.put(id, ConnectionRoute.read(runtime, id));
                    } catch (RuntimeException failure) {
                        result.put(id, new ConnectionRoute(ConnectionRoute.Kind.UNKNOWN, List.of()));
                    }
                }
                Map<String, ConnectionRoute> snapshot = Map.copyOf(result);
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    pending = false;
                    if (!closed.get() && expected == generation) {
                        states = snapshot;
                        render();
                    }
                    return false;
                });
            });
        } catch (RejectedExecutionException failure) {
            pending = false;
            dirty.set(true);
        }
    }

    private void render() {
        if (selected != null) {
            ConnectionRoute state = states.get(selected);
            if (state == null)
                ConnectionRoute.applyUnknown(label, "Checking…");
            else
                state.apply(label);
        }
        sidebar.updateConnections(states);
    }
}
