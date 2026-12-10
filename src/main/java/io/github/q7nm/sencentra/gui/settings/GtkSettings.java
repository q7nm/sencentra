package io.github.q7nm.sencentra.gui.settings;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.clear;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;

import java.util.LinkedHashMap;
import java.util.Map;

import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.settings.pages.AppearanceSettingsPage;
import io.github.q7nm.sencentra.gui.settings.pages.BackupSettingsPage;
import io.github.q7nm.sencentra.gui.settings.pages.NetworkSettingsPage;
import io.github.q7nm.sencentra.gui.settings.pages.NotificationsSettingsPage;
import io.github.q7nm.sencentra.gui.settings.pages.PrivacySettingsPage;
import io.github.q7nm.sencentra.gui.settings.pages.RelaySettingsPage;
import io.github.q7nm.sencentra.gui.settings.pages.SecuritySettingsPage;
import io.github.q7nm.sencentra.gui.settings.pages.StorageSettingsPage;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;

public final class GtkSettings {

    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final SettingsForm form;
    private final Map<Button, Runnable> sections = new LinkedHashMap<>();

    public GtkSettings(GtkPanels.Panel panel, NodeRuntime runtime, Runnable changed) {
        this.panel = panel;
        this.runtime = runtime;
        this.form = new SettingsForm(panel, runtime, changed);
    }

    public void show() {
        clear(panel.navigation);
        sections.clear();
        Button appearance = add("Appearance", SencentraIcons.Kind.APPEARANCE, new AppearanceSettingsPage(form)::show);
        add("Network", SencentraIcons.Kind.NETWORK, new NetworkSettingsPage(form)::show);
        add("Privacy", SencentraIcons.Kind.PRIVACY, new PrivacySettingsPage(form)::show);
        add("Notifications", SencentraIcons.Kind.BELL, new NotificationsSettingsPage(form)::show);
        add("Relay", SencentraIcons.Kind.RELAY, new RelaySettingsPage(form)::show);
        add("Files and storage", SencentraIcons.Kind.STORAGE, new StorageSettingsPage(form)::show);
        add("Backups", SencentraIcons.Kind.BACKUP, () -> new BackupSettingsPage(panel, runtime).show());
        add("Security", SencentraIcons.Kind.SECURITY, new SecuritySettingsPage(form)::show);
        select(appearance);
    }

    private Button add(String title, SencentraIcons.Kind kind, Runnable page) {

        Button button = new Button();
        Label caption = label(title);
        caption.setXalign(0);
        caption.setHexpand(true);
        Box row = new Box(Orientation.HORIZONTAL, 10);
        row.append(SencentraIcons.create(kind));
        row.append(caption);
        button.setChild(row);
        button.setHexpand(true);
        button.addCssClass("flat");
        button.addCssClass("sencentra-settings-nav");
        panel.navigation.append(button);
        sections.put(button, page);
        button.onClicked(() -> select(button));
        return button;
    }

    private void select(Button button) {
        if (panel.busy || panel.closed)
            return;
        sections.keySet().forEach(item -> {
            item.removeCssClass("sencentra-selected");
        });
        button.addCssClass("sencentra-selected");
        sections.get(button).run();
    }
}
