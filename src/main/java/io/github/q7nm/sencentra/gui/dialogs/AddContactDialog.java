package io.github.q7nm.sencentra.gui.dialogs;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.button;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.configureVerticalScroll;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.confirm;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import org.gnome.adw.ExpanderRow;
import org.gnome.adw.PreferencesGroup;
import org.gnome.adw.PreferencesRow;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Stack;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.gui.widgets.GtkMotion;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.peer.DirectoryEntry;

final class AddContactDialog {

    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final Consumer<DirectoryEntry> saved;
    private final ExecutorService worker;

    AddContactDialog(GtkPanels.Panel panel, NodeRuntime runtime, ExecutorService worker,
            Consumer<DirectoryEntry> saved) {
        this.panel = panel;
        this.runtime = runtime;
        this.saved = saved;
        this.worker = worker;
    }

    void show() {
        Stack pages = new Stack();
        pages.setVhomogeneous(true);
        pages.setHhomogeneous(true);
        pages.setVexpand(true);
        panel.body.setVexpand(true);
        panel.nativeDialog().setContentWidth(440);
        panel.nativeDialog().setContentHeight(500);
        panel.body.setMarginTop(14);
        panel.body.setMarginBottom(12);
        panel.body.setMarginStart(16);
        panel.body.setMarginEnd(16);
        Box body = new Box(Orientation.VERTICAL, 8);
        body.setMarginEnd(22);
        body.setMarginBottom(4);

        Box identity = FormFields.card();
        Entry id = FormFields.entry(identity, tr("Node ID"), "", "64-character Node ID", 128);
        Entry name = FormFields.entry(identity, tr("Name (optional)"), "", tr("Use their display name"), 64);
        var preview = new ContactPreview(panel, runtime, worker, id, name);
        body.append(preview.widget());
        body.append(identity);

        var options = new ExpanderRow();
        options.setUseMarkup(false);
        options.setTitle(tr("Advanced connection settings"));
        options.setExpanded(false);
        Box addressRow = new Box(Orientation.HORIZONTAL, 10);
        Box addressField = new Box(Orientation.VERTICAL, 4);
        addressField.setHexpand(true);
        Label addressLabel = label(tr("Address (optional)"));
        addressLabel.addCssClass("dim-label");
        Entry host = FormFields.input("", tr("IPv4, IPv6 or hostname"), 255);
        addressField.append(addressLabel);
        addressField.append(host);
        Box portField = new Box(Orientation.VERTICAL, 4);
        Label portLabel = label(tr("TCP port"));
        portLabel.addCssClass("dim-label");
        Entry port = FormFields.input("", Integer.toString(NetworkLimits.DEFAULT_PORT), 5);
        port.setWidthChars(5);
        port.setMaxWidthChars(5);
        port.setHexpand(false);
        portField.append(portLabel);
        portField.append(port);
        addressRow.append(addressField);
        addressRow.append(portField);
        addressRow.setMarginStart(16);
        addressRow.setMarginEnd(16);
        addressRow.setMarginTop(12);
        addressRow.setMarginBottom(12);
        var connection = new PreferencesRow();
        connection.setActivatable(false);
        connection.setSelectable(false);
        connection.setChild(addressRow);
        options.addRow(connection);
        var extra = new PreferencesGroup();
        extra.add(options);
        body.append(extra);

        Label error = label("");
        error.addCssClass("error");
        error.setVisible(false);
        body.append(error);
        Box actions = new Box(Orientation.HORIZONTAL, 8);
        actions.setHalign(Align.END);
        Button cancel = button(actions, tr("Cancel"), panel::close);
        cancel.addCssClass("flat");
        Button add = Button.withLabel(tr("Add contact"));
        add.addCssClass("suggested-action");
        actions.append(add);

        Runnable submit = () -> {
            if (panel.closed || panel.busy || !"form".equals(pages.getVisibleChildName()))
                return;
            String node = id.getText().strip().toLowerCase(Locale.ROOT);
            String nickname = preview.nickname();
            String address = host.getText().strip(), portText = port.getText().strip();
            if (!NodeIdentity.isCanonicalId(node) || node.equals(runtime.getNodeId())) {
                invalid(error, id, tr("Enter another node's complete 64-character hexadecimal ID."));
                return;
            }
            if (nickname.length() > 64 || nickname.chars().anyMatch(Character::isISOControl)) {
                invalid(error, name, tr("Invalid contact name."));
                return;
            }
            Integer number = null;
            if (address.isEmpty() && !portText.isEmpty()) {
                options.setExpanded(true);
                invalid(error, host, tr("Enter an address when specifying a port."));
                return;
            }
            if (!address.isEmpty()) {
                try {
                    if (address.length() > 255
                            || address.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c)))
                        throw new IllegalArgumentException();
                    number = portText.isEmpty() ? NetworkLimits.DEFAULT_PORT : Integer.valueOf(portText);
                    if (number < 1 || number > 65535)
                        throw new IllegalArgumentException();
                } catch (IllegalArgumentException failure) {
                    options.setExpanded(true);
                    invalid(error, port, tr("Enter a valid address and port (1–65535)."));
                    return;
                }
            }
            error.setVisible(false);
            Integer connectionPort = number;
            Runnable save = () -> panel.run(() -> {
                var service = runtime.getContactService();
                service.addContact(node, nickname.isEmpty() ? null : nickname, address.isEmpty() ? null : address,
                        connectionPort);
                if (!runtime.getBlockedPeers().contains(node)) {
                    try {
                        service.resolveContact(node);
                    } catch (RuntimeException _) {
                    }
                }
                return service.getEntry(node);
            }, entry -> {
                panel.onDismiss = () -> saved.accept(Objects.requireNonNull(entry));
                panel.close();
            });
            if (preview.isKnown(node))
                save.run();
            else
                confirm(panel.window,
                        tr("This Node ID has not been discovered yet. It may be offline or incorrect. Add it anyway?"),
                        tr("Add contact"), save);
        };
        add.onClicked(submit::run);
        for (Entry input : List.of(id, name, host, port)) {
            input.onActivate(submit::run);
            input.onChanged(() -> error.setVisible(false));
        }
        Button discover = new Button();
        discover.addCssClass("flat");
        Box row = new Box(Orientation.HORIZONTAL, 8);
        row.append(SencentraIcons.create(SencentraIcons.Kind.NETWORK));
        Label browseTitle = label(tr("Browse discovered nodes"));
        browseTitle.setHexpand(true);
        row.append(browseTitle);
        row.append(SencentraIcons.create(SencentraIcons.Kind.RIGHT));
        discover.setChild(row);
        discover.setHalign(Align.FILL);
        body.append(discover);

        Runnable back = () -> {
            GtkMotion.slide(pages, "form", false);
            panel.nativeDialog().setDefaultWidget(add);
            discover.grabFocus();
        };
        var nodes = new DiscoveredNodesPage(panel, runtime, worker, back, entry -> {
            String prior = id.getText().strip();
            if (!prior.equalsIgnoreCase(entry.nodeId())) {
                host.setText("");
                port.setText("");
            }
            id.setText(entry.nodeId());
            back.run();
            name.grabFocus();
        });
        ScrolledWindow formScroll = new ScrolledWindow();
        configureVerticalScroll(formScroll);
        formScroll.setPropagateNaturalHeight(false);
        formScroll.setPropagateNaturalWidth(false);
        formScroll.setVexpand(true);
        formScroll.setChild(body);
        Box formPage = new Box(Orientation.VERTICAL, 8);
        formPage.setVexpand(true);
        formPage.append(formScroll);
        formPage.append(actions);
        pages.addNamed(formPage, "form");
        pages.addNamed(nodes.widget(), "nodes");
        panel.mouseNavigateBack = () -> {
            if (!"nodes".equals(pages.getVisibleChildName()))
                return false;
            if (!panel.closed && !panel.busy) {
                nodes.leave();
                back.run();
            }
            return true;
        };
        pages.setVisibleChildName("form");
        panel.body.append(pages);
        discover.onClicked(() -> {
            if (panel.closed || panel.busy)
                return;
            panel.nativeDialog().setDefaultWidget(null);
            GtkMotion.slide(pages, "nodes", true);
            nodes.enter();
        });
        panel.nativeDialog().setDefaultWidget(add);
        panel.present();
        id.grabFocus();
    }

    private static void invalid(Label error, Entry input, String message) {
        error.setText(message);
        error.setVisible(true);
        input.grabFocus();
    }
}
