package io.github.q7nm.sencentra.gui.dialogs;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.NetworkEndpoint;
import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.gui.widgets.GtkMotion;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Stack;
import org.gnome.gtk.ScrolledWindow;

import java.util.concurrent.ExecutorService;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.clear;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.copyableLabel;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.scroll;

final class ChatSettingsNavigation {
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final String peer;
    private final Stack pages;
    private ScrolledWindow profileScroll;
    private final Box profile = new Box(Orientation.VERTICAL, 12);
    private ConnectionRouteSection route;
    private long profileGeneration;

    ChatSettingsNavigation(GtkPanels.Panel panel, NodeRuntime runtime, ExecutorService worker, String peer) {
        this.panel = panel;
        this.runtime = runtime;
        this.worker = worker;
        this.peer = peer;
        pages = panel.chatPages;
        panel.mouseNavigateBack = this::back;
    }

    void openRoute() {
        if (panel.closed || panel.busy || !current("settings"))
            return;
        if (route == null) {
            Box content = body();
            Box card = FormFields.card();
            content.append(card);
            pages.addNamed(page("Connection route", content), "route");
            route = new ConnectionRouteSection(panel, runtime, worker, peer, card,
                    () -> current("route"), this::openProfile);
            GtkMotion.slide(pages, "route", true);
            route.start();
        } else {
            GtkMotion.slide(pages, "route", true);
            route.reopen();
        }
    }

    private boolean current(String page) {
        return page.equals(pages.getVisibleChildName());
    }

    private boolean back() {
        if (current("settings"))
            return false;
        if (panel.closed || panel.busy)
            return true;
        if (current("profile")) {
            profileGeneration++;
            GtkMotion.slide(pages, "route", false);
            route.reopen();
        } else
            GtkMotion.slide(pages, "settings", false);
        return true;
    }

    private Box body() {
        Box body = new Box(Orientation.VERTICAL, 12);
        inset(body);
        return body;
    }

    private static void inset(Box body) {
        body.setMarginStart(16);
        body.setMarginEnd(16);
        body.setMarginTop(14);
        body.setMarginBottom(16);
        body.addCssClass("sencentra-dialog");
    }

    private Box page(String title, Box content) {
        Box page = new Box(Orientation.VERTICAL, 0);
        Box bar = new Box(Orientation.HORIZONTAL, 8);
        bar.setMarginStart(12);
        bar.setMarginEnd(12);
        bar.setMarginTop(8);
        bar.setMarginBottom(8);
        Button back = new Button();
        back.addCssClass("flat");
        back.setChild(SencentraIcons.create(SencentraIcons.Kind.LEFT));
        back.setTooltipText("Back");
        back.onClicked(() -> back());
        Label heading = label(title);
        heading.addCssClass("heading");
        heading.setHexpand(true);
        heading.setHalign(Align.CENTER);
        Box balance = new Box(Orientation.HORIZONTAL, 0);
        balance.setSizeRequest(36, -1);
        bar.append(back);
        bar.append(heading);
        bar.append(balance);
        page.append(bar);
        ScrolledWindow viewport = scroll(content);
        if (content == profile)
            profileScroll = viewport;
        page.append(viewport);
        return page;
    }

    private void openProfile(ConnectionRouteSection.Participant person) {
        if (panel.closed || panel.busy || !current("route"))
            return;
        long expected = ++profileGeneration;
        clear(profile);
        if (profile.getParent() == null) {
            inset(profile);
            profile.addCssClass("sencentra-chat-settings");
            pages.addNamed(page("Node profile", profile), "profile");
        }
        if (person.self() != null) {
            AvatarView avatar = new AvatarView(72);
            avatar.setImage(person.avatar());
            Label status = label(person.self().status() == null ? "" : person.self().status());
            status.addCssClass("dim-label");
            status.setVisible(!status.getText().isBlank());
            Label description = label(person.self().description() == null ? "" : person.self().description());
            description.setVisible(!description.getText().isBlank());
            profile.append(ProfileIdentityView.header(avatar, person.name(), status, description));
        } else {
            RemoteProfileView remote = new RemoteProfileView(person.id(), person.name());
            profile.append(remote.widget());
            remote.showAvatar(person.avatar());
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                if (!panel.closed && current("profile") && expected == profileGeneration) {
                    remote.refresh(runtime, worker,
                            () -> !panel.closed && !panel.busy && current("profile") && expected == profileGeneration);
                    remote.request(runtime, worker,
                            () -> !panel.closed && !panel.busy && current("profile") && expected == profileGeneration);
                }
                return false;
            });
        }
        Label heading = label("Identity");
        heading.addCssClass("heading");
        profile.append(heading);
        Box card = FormFields.card();
        Label role = label(person.role());
        role.addCssClass("dim-label");
        FormFields.append(card, role);
        FormFields.append(card, ProfileIdentityView.nodeIdRow(person.id()));
        profile.append(card);
        appendAddresses(person);
        profileScroll.getVadjustment().setValue(0);
        GtkMotion.slide(pages, "profile", true);
    }

    private void appendAddresses(ConnectionRouteSection.Participant person) {
        Label heading = label("Network addresses");
        heading.addCssClass("heading");
        profile.append(heading);
        Box card = FormFields.card();
        if (person.connectedEndpoint() != null) {
            FormFields.append(card, addressRow("Observed TCP endpoint", person.connectedEndpoint()));
            Label note = label(
                    "Observed from your device when the route was read. An incoming TCP port may be temporary.");
            note.addCssClass("dim-label");
            note.addCssClass("caption");
            FormFields.append(card, note);
        }
        String title = "You".equals(person.role()) ? "Advertised address" : "Known address";
        if (person.knownEndpoints() == null) {
            FormFields.append(card, label("Address information unavailable."));
        } else if (person.knownEndpoints().isEmpty()) {
            FormFields.append(card, label("No known addresses."));
        } else {
            for (NetworkEndpoint endpoint : person.knownEndpoints())
                FormFields.append(card, addressRow(title, endpoint));
        }
        Label explanation = label(
                "Known and advertised addresses are not evidence of the TCP links between remote nodes.");
        explanation.addCssClass("dim-label");
        explanation.addCssClass("caption");
        FormFields.append(card, explanation);
        profile.append(card);
    }

    private static Box addressRow(String title, NetworkEndpoint endpoint) {
        Box row = new Box(Orientation.VERTICAL, 5);
        Label heading = label(title);
        heading.addCssClass("dim-label");
        row.append(heading);
        Box line = new Box(Orientation.HORIZONTAL, 8);
        Label address = copyableLabel(endpoint.display());
        address.addCssClass("monospace");
        address.setHexpand(true);
        Button copy = new Button();
        copy.setChild(SencentraIcons.create(SencentraIcons.Kind.COPY));
        copy.addCssClass("sencentra-chat-action");
        copy.setTooltipText("Copy address");
        copy.onClicked(() -> copy.getClipboard().setText(endpoint.display()));
        line.append(address);
        line.append(copy);
        row.append(line);
        return row;
    }
}
