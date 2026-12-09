package io.github.q7nm.sencentra.gui.dialogs;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.clear;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.copyableRow;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.scroll;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.concurrent.ExecutorService;

import org.gnome.adw.HeaderBar;
import org.gnome.adw.NavigationPage;
import org.gnome.adw.NavigationView;
import org.gnome.adw.ToolbarView;
import org.gnome.glib.GLib;
import org.gnome.gtk.Box;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.ScrolledWindow;

import io.github.q7nm.sencentra.app.NetworkEndpoint;
import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import io.github.q7nm.sencentra.gui.widgets.FormFields;

final class ChatSettingsNavigation {

    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final String peer;
    private final NavigationView pages;
    private ScrolledWindow profileScroll;
    private final Box profile = new Box(Orientation.VERTICAL, 12);
    private NavigationPage routePage, profilePage;
    private ConnectionRouteSection route;
    private long profileGeneration;

    ChatSettingsNavigation(GtkPanels.Panel panel, NodeRuntime runtime, ExecutorService worker, String peer) {
        this.panel = panel;
        this.runtime = runtime;
        this.worker = worker;
        this.peer = peer;
        pages = panel.chatPages;
        panel.mouseNavigateBack = pages::pop;
        pages.onPopped(page -> {
            if (profilePage != null && profilePage.equals(page)) {
                profileGeneration++;
                if (route != null)
                    route.reopen();
            }
        });
    }

    void openRoute() {
        if (panel.closed || panel.busy || !current("settings"))
            return;
        if (route == null) {
            Box content = body();
            Box card = FormFields.card();
            content.append(card);
            routePage = page(tr("Connection route"), "route", content);
            route = new ConnectionRouteSection(panel, runtime, worker, peer, card, () -> current("route"),
                    this::openProfile);
            pages.push(routePage);
            route.start();
        } else {
            pages.push(routePage);
            route.reopen();
        }
    }

    private boolean current(String page) {
        var visible = pages.getVisiblePage();
        return visible != null && page.equals(visible.getTag());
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
    }

    private NavigationPage page(String title, String tag, Box content) {
        var toolbar = new ToolbarView();
        toolbar.addTopBar(new HeaderBar());
        ScrolledWindow viewport = scroll(content);
        if (content == profile)
            profileScroll = viewport;
        toolbar.setContent(viewport);
        return NavigationPage.withTag(toolbar, title, tag);
    }

    private void openProfile(ConnectionRouteSection.Participant person) {
        if (panel.closed || panel.busy || !current("route"))
            return;
        long expected = ++profileGeneration;
        clear(profile);
        if (profilePage == null) {
            inset(profile);
            profilePage = page(tr("Node profile"), "profile", profile);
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
        Label heading = label(tr("Identity"));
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
        pages.push(profilePage);
    }

    private void appendAddresses(ConnectionRouteSection.Participant person) {
        Label heading = label(tr("Network addresses"));
        heading.addCssClass("heading");
        profile.append(heading);
        Box card = FormFields.card();
        if (person.connectedEndpoint() != null) {
            FormFields.append(card,
                    copyableRow(tr("Observed TCP endpoint"), person.connectedEndpoint().display(), tr("Copy address")));
            Label note = label(
                    tr("Observed from your device when the route was read. An incoming TCP port may be temporary."));
            note.addCssClass("dim-label");
            note.addCssClass("caption");
            FormFields.append(card, note);
        }
        String title = "You".equals(person.role()) ? tr("Advertised address") : tr("Known address");
        if (person.knownEndpoints() == null) {
            FormFields.append(card, label(tr("Address information unavailable.")));
        } else if (person.knownEndpoints().isEmpty()) {
            FormFields.append(card, label(tr("No known addresses.")));
        } else {
            for (NetworkEndpoint endpoint : person.knownEndpoints())
                FormFields.append(card, copyableRow(title, endpoint.display(), tr("Copy address")));
        }
        Label explanation = label(
                tr("Known and advertised addresses are not evidence of the TCP links between remote nodes."));
        explanation.addCssClass("dim-label");
        explanation.addCssClass("caption");
        FormFields.append(card, explanation);
        profile.append(card);
    }
}
