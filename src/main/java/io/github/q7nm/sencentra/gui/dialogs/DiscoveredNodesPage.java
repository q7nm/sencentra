package io.github.q7nm.sencentra.gui.dialogs;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.GtkMotion;
import io.github.q7nm.sencentra.gui.widgets.PeerAvatarCache;
import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import io.github.q7nm.sencentra.peer.DirectoryEntry;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.CssProvider;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Gtk;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Widget;
import org.gnome.gtk.Window;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.compactLabel;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.configureVerticalScroll;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;

final class DiscoveredNodesPage {
    private static final int BATCH_SIZE = 30;
    private static final double PREFETCH_DISTANCE = 160;

    private record Request(String query, int limit, long generation) {
    }

    private record NodeView(DirectoryEntry entry, byte[] avatar) {
    }

    private final PeerAvatarCache avatars = new PeerAvatarCache(80, Integer.MAX_VALUE);
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final Consumer<DirectoryEntry> selected;
    private final Box root = new Box(Orientation.VERTICAL, 12);
    private final Box rows = new Box(Orientation.VERTICAL, 0);
    private final Entry search = FormFields.input("", "Search by name or Node ID", 256);
    private final Label status = label("");
    private final ScrolledWindow scroll = new ScrolledWindow();
    private final LinkedHashMap<String, NodeRow> views = new LinkedHashMap<>();
    private static CssProvider styles;
    private List<NodeView> renderedEntries = List.of();
    private Request rendered;
    private int limit = BATCH_SIZE;
    private long generation;
    private boolean active, loading, more, failed, checkQueued, rendering;

    DiscoveredNodesPage(GtkPanels.Panel panel, NodeRuntime runtime, ExecutorService worker, Runnable back,
            Consumer<DirectoryEntry> selected) {
        this.panel = panel;
        this.runtime = runtime;
        this.worker = worker;
        this.selected = selected;
        installStyle(panel.window);
        Box header = new Box(Orientation.HORIZONTAL, 8);
        Button returnButton = new Button();
        returnButton.addCssClass("flat");
        returnButton.setChild(SencentraIcons.create(SencentraIcons.Kind.LEFT));
        returnButton.setTooltipText("Back to new contact");
        returnButton.onClicked(() -> {
            leave();
            back.run();
        });
        header.append(returnButton);
        Label title = label("Discovered nodes");
        title.addCssClass("title-1");
        title.setHexpand(true);
        header.append(title);
        root.append(header);
        root.append(search);
        Label description = label("Known nodes, including offline ones.");
        description.setTooltipText("Green dot: directly connected. No dot: current availability unknown.");
        description.addCssClass("dim-label");
        root.append(description);
        configureVerticalScroll(scroll);
        scroll.setSizeRequest(-1, 240);
        scroll.setPropagateNaturalWidth(false);
        scroll.setPropagateNaturalHeight(false);
        rows.setMarginEnd(8);
        scroll.setVexpand(true);
        rows.addCssClass("sencentra-form-card");
        scroll.setChild(rows);
        root.append(scroll);
        status.addCssClass("dim-label");
        status.setVisible(false);
        root.append(status);
        var adjustment = scroll.getVadjustment();
        adjustment.onNotify("value", ignored -> schedulePrefetch());
        adjustment.onNotify("upper", ignored -> schedulePrefetch());
        adjustment.onNotify("page-size", ignored -> schedulePrefetch());
        search.onChanged(() -> {
            limit = BATCH_SIZE;
            more = false;
            failed = false;
            long expected = ++generation;
            rows.setSensitive(false);
            adjustment.setValue(adjustment.getLower());
            GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 180, () -> {
                if (active && expected == generation)
                    load();
                return false;
            });
        });
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 3000, () -> {
            if (panel.closed)
                return false;
            if (active) {
                prioritizeVisibleProfiles();
                load();
            }
            return true;
        });
    }

    Box widget() {
        return root;
    }

    void enter() {
        active = true;
        search.grabFocus();
        prioritizeVisibleProfiles();
        load();
    }

    void leave() {
        active = false;
    }

    private Request request() {
        return new Request(search.getText(), limit, generation);
    }

    private boolean currentQuery() {
        return rendered != null && rendered.generation() == generation;
    }

    private void schedulePrefetch() {
        if (!active || panel.closed || checkQueued)
            return;
        checkQueued = true;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            checkQueued = false;
            maybePrefetch();
            return false;
        });
    }

    private void maybePrefetch() {
        prioritizeVisibleProfiles();
        if (!active || panel.closed || loading || rendering || failed || !more || !currentQuery()
                || !scroll.getMapped() || limit > Integer.MAX_VALUE - BATCH_SIZE - 1)
            return;
        var adjustment = scroll.getVadjustment();
        if (adjustment.getPageSize() <= 0)
            return;
        double remaining = adjustment.getUpper() - adjustment.getPageSize() - adjustment.getValue();
        if (remaining > PREFETCH_DISTANCE)
            return;
        limit += BATCH_SIZE;
        load();
    }

    private void prioritizeVisibleProfiles() {
        if (!active || panel.closed || !currentQuery() || renderedEntries.isEmpty())
            return;
        var adjustment = scroll.getVadjustment();
        double rowHeight = Math.max(40, adjustment.getUpper() / renderedEntries.size());
        int first = Math.max(0, Math.min(renderedEntries.size() - 1, (int) (adjustment.getValue() / rowHeight)));
        int end = Math.min(renderedEntries.size(),
                first + Math.min(16, Math.max(4, (int) Math.ceil(adjustment.getPageSize() / rowHeight) + 3)));
        var peers = new ArrayList<String>();
        for (int i = first; i < end; i++)
            peers.add(renderedEntries.get(i).entry().nodeId());
        runtime.prioritizePeerProfiles(peers);
    }

    private void load() {
        if (!active || panel.closed || loading)
            return;
        loading = true;
        Request requested = request();
        if (!currentQuery()) {
            status.setText("Finding nodes…");
            status.setVisible(true);
        }
        try {
            worker.execute(() -> {
                try {
                    List<DirectoryEntry> entries = runtime.getContactService().discoveredPrefix(requested.query(),
                            requested.limit() + 1);
                    var ids = new HashSet<String>();
                    for (DirectoryEntry entry : entries)
                        ids.add(entry.nodeId());
                    avatars.retainPeers(ids);
                    List<NodeView> result = entries.stream().<NodeView>map(entry -> new NodeView(entry,
                            avatars.peer(runtime, entry.nodeId(), entry.label()))).toList();
                    GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                        finish(requested, result);
                        return false;
                    });
                } catch (Exception error) {
                    GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                        failed(requested);
                        return false;
                    });
                }
            });
        } catch (RuntimeException error) {
            failed(requested);
        }
    }

    private void failed(Request requested) {
        loading = false;
        if (panel.closed || !active)
            return;
        if (!requested.equals(request())) {
            load();
            return;
        }
        failed = true;
        status.setText("Could not load discovered nodes.");
        status.setVisible(true);
    }

    private void finish(Request requested, List<NodeView> result) {
        loading = false;
        if (panel.closed || !active)
            return;
        if (!requested.equals(request())) {
            load();
            return;
        }
        failed = false;
        more = result.size() > requested.limit();
        List<NodeView> visible = List.copyOf(result.subList(0, Math.min(requested.limit(), result.size())));
        boolean newQuery = !currentQuery();
        boolean changed = newQuery || !visible.equals(renderedEntries);
        rendered = requested;
        renderedEntries = visible;
        rendering = true;
        try {
            if (changed) {
                renderRows(visible);
                if (newQuery && !visible.isEmpty())
                    GtkMotion.fadeIn(rows, GtkMotion.SHORT);
            }
            rows.setSensitive(true);
            status.setText(visible.isEmpty() ? "No matching nodes." : "");
            status.setVisible(visible.isEmpty());
            if (newQuery) {
                var adjustment = scroll.getVadjustment();
                adjustment.setValue(adjustment.getLower());
            }
        } finally {
            rendering = false;
        }
        schedulePrefetch();
    }

    private void renderRows(List<NodeView> entries) {
        var ids = new HashSet<String>();
        for (NodeView value : entries)
            ids.add(value.entry().nodeId());
        var iterator = views.entrySet().iterator();
        while (iterator.hasNext()) {
            var item = iterator.next();
            if (!ids.contains(item.getKey())) {
                rows.remove(item.getValue().button);
                iterator.remove();
            }
        }
        Widget previousRow = null;
        for (NodeView value : entries) {
            String node = value.entry().nodeId();
            NodeRow row = views.get(node);
            if (row == null) {
                row = new NodeRow();
                views.put(node, row);
                rows.insertChildAfter(row.button, previousRow);
            }
            row.update(value);
            if (!Objects.equals(row.button.getPrevSibling(), previousRow))
                rows.reorderChildAfter(row.button, previousRow);
            previousRow = row.button;
        }
    }

    private final class NodeRow {
        final Button button = new Button();
        private final Label name = new Label("");
        private final AvatarView avatar = new AvatarView(40);
        private final Box connectionDot = new Box(Orientation.HORIZONTAL, 0);
        private NodeView current;

        NodeRow() {
            button.addCssClass("sencentra-discovery-row");
            button.setHexpand(true);
            Box line = new Box(Orientation.HORIZONTAL, 10);
            line.append(avatar.widget());
            compactLabel(name);
            name.setMaxWidthChars(24);
            name.setHexpand(true);
            name.addCssClass("heading");
            line.append(name);
            connectionDot.setSizeRequest(8, 8);
            connectionDot.setHalign(Align.CENTER);
            connectionDot.setValign(Align.CENTER);
            connectionDot.addCssClass("sencentra-connection-dot");
            line.append(connectionDot);
            line.append(SencentraIcons.create(SencentraIcons.Kind.RIGHT));
            button.setChild(line);
            button.onClicked(() -> {
                if (current == null || !active || panel.closed || panel.busy || !currentQuery())
                    return;
                leave();
                selected.accept(current.entry());
            });
        }

        void update(NodeView value) {
            if (value.equals(current))
                return;
            if (current == null || current.avatar() != value.avatar())
                avatar.setImage(value.avatar());
            current = value;
            DirectoryEntry entry = value.entry();
            name.setText(entry.label().equals(entry.nodeId()) ? "Unnamed node" : entry.label());
            if (entry.directlyConnected())
                connectionDot.addCssClass("sencentra-directly-connected");
            else
                connectionDot.removeCssClass("sencentra-directly-connected");
            button.setTooltipText(entry.nodeId() + "\n"
                    + (entry.directlyConnected() ? "Directly connected" : "Known node · availability unknown"));
        }
    }

    private static void installStyle(Window window) {
        if (styles != null)
            return;
        styles = new CssProvider();
        styles.loadFromString("""
                .sencentra-discovery-row {
                    border: none;
                    box-shadow: none;
                    background-image: none;
                    background-color: transparent;
                    border-radius: 8px;
                    padding: 7px 10px;
                    transition: background-color 160ms ease-out;
                }
                .sencentra-connection-dot {
                    border-radius: 4px;
                    background-color: transparent;
                    transition: background-color 160ms ease-out;
                }
                .sencentra-connection-dot.sencentra-directly-connected { background-color: #438d67; }
                .sencentra-discovery-row:hover { background-color: alpha(currentColor, 0.075); }
                .sencentra-discovery-row:active { background-color: alpha(currentColor, 0.15); }
                """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(), styles, 600);
    }
}
