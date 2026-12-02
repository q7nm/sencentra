package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.gui.widgets.UiUpdates;
import org.gnome.adw.HeaderBar;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.MenuButton;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Popover;
import org.gnome.gtk.Separator;
import org.gnome.gtk.ToggleButton;

/** Window-wide actions and a read-only summary of local network state. */
final class WindowHeaderControls {
    private final Button add = new Button();
    private final ToggleButton search = new ToggleButton();
    private final MenuButton network = new MenuButton();
    private final Popover details = new Popover();
    private final Label state = new Label("Loading…");
    private final Label peers = new Label("—");
    private final Label routes = new Label("—");
    private final Label port = new Label("—");
    private boolean syncingSearch;

    void install(HeaderBar header, Runnable addContact, Runnable toggleSearch, Runnable settings) {
        add.setIconName("list-add-symbolic");
        add.setTooltipText("Add contact");
        add.onClicked(addContact::run);
        search.setIconName("system-search-symbolic");
        search.setTooltipText("Global search (Ctrl+F)");
        search.onToggled(() -> { if (!syncingSearch) toggleSearch.run(); });
        header.packStart(add);
        header.packStart(search);

        network.setIconName("network-offline-symbolic");
        network.setTooltipText("Network status");
        Box content = new Box(Orientation.VERTICAL, 10);
        content.setMarginStart(12); content.setMarginEnd(12);
        content.setMarginTop(12); content.setMarginBottom(12);
        content.setSizeRequest(230, -1);
        Label title = new Label("Network status");
        title.addCssClass("heading");
        title.setHalign(Align.START);
        content.append(title);
        state.setHalign(Align.START);
        state.addCssClass("dim-label");
        content.append(state);
        content.append(new Separator(Orientation.HORIZONTAL));
        content.append(metric("Directly connected peers", peers));
        content.append(metric("Known routes", routes));
        content.append(metric("Local listening port", port));
        content.append(new Separator(Orientation.HORIZONTAL));
        Button open = new Button();
        open.setLabel("Network settings");
        open.addCssClass("flat");
        open.onClicked(() -> {
            details.popdown();
            settings.run();
        });
        content.append(open);
        details.setChild(content);
        network.setPopover(details);
        header.packEnd(network);
    }

    private static Box metric(String title, Label value) {
        Box row = new Box(Orientation.HORIZONTAL, 12);
        Label label = new Label(title);
        label.setHalign(Align.START);
        label.setHexpand(true);
        value.setHalign(Align.END);
        row.append(label);
        row.append(value);
        return row;
    }

    void updateNetwork(boolean running, int connected, int routeCount, int localPort) {
        String icon = connected > 0 ? "network-transmit-receive-symbolic" : "network-offline-symbolic";
        if (!icon.equals(network.getIconName())) network.setIconName(icon);
        String summary = !running ? "Network listener stopped"
                : connected == 0 ? "No direct peers" : "Direct peers connected";
        UiUpdates.text(state, summary);
        UiUpdates.text(peers, Integer.toString(connected));
        UiUpdates.text(routes, Integer.toString(routeCount));
        UiUpdates.text(port, running ? Integer.toString(localPort) : "—");
        UiUpdates.tooltip(network, "Network status · " + summary);
    }

    void searching(boolean active) {
        if (search.getActive() == active) return;
        syncingSearch = true;
        try { search.setActive(active); }
        finally { syncingSearch = false; }
    }

    void focusSearch() { search.grabFocus(); }

    boolean popoverOpen() { return details.getMapped(); }

    void setActionsEnabled(boolean enabled) {
        UiUpdates.sensitive(add, enabled);
        UiUpdates.sensitive(search, enabled);
        UiUpdates.sensitive(network, enabled);
    }
}
