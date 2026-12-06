package io.github.q7nm.sencentra.gui.settings.pages;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.notifications.NotificationPreferences;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm;
import org.gnome.adw.SwitchRow;

public final class NotificationsSettingsPage {

    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private boolean restoring;

    public NotificationsSettingsPage(SettingsForm form) {
        this.form = form;
        this.panel = form.panel();
        this.runtime = form.runtime();
    }

    public void show() {
        form.page("Notifications");
        form.section("Delivery and previews");
        var service = runtime.getNotificationService();
        var prefs = panel.notificationPreferences();
        var enabled = form.toggle("Enable notifications", prefs.enabled());
        var messages = form.toggle("New messages", prefs.messageAlerts());
        var files = form.toggle("Incoming file offers", prefs.fileAlerts());
        var sender = form.toggle("Show sender name and avatar", prefs.sender());
        var previews = form.toggle("Show message previews (may expose text on screen)", prefs.previews());
        var sound = form.toggle("Play notification sound", prefs.sound());
        panel.onNotificationSaveFailure(actual -> {
            if (panel.closed || !panel.currentPage(previews))
                return;
            restoring = true;
            try {
                if (enabled.getActive() != actual.enabled())
                    enabled.setActive(actual.enabled());
                if (messages.getActive() != actual.messageAlerts())
                    messages.setActive(actual.messageAlerts());
                if (files.getActive() != actual.fileAlerts())
                    files.setActive(actual.fileAlerts());
                if (sender.getActive() != actual.sender())
                    sender.setActive(actual.sender());
                if (previews.getActive() != actual.previews())
                    previews.setActive(actual.previews());
                if (sound.getActive() != actual.sound())
                    sound.setActive(actual.sound());
            } finally {
                restoring = false;
            }
            panel.status.setText("Could not save notification preferences.");
        });
        form.info(
                "Changes are saved automatically. Desktop notifications use your operating system. Sound and visibility also depend on system notification permissions and settings.");
        for (var control : new SwitchRow[] { enabled, messages, files, sender, previews, sound })
            control.onNotify("active", ignored -> {
                if (restoring || panel.closed || !panel.currentPage(previews))
                    return;
                panel.saveNotificationPreferences(new NotificationPreferences(enabled.getActive(), messages.getActive(),
                        files.getActive(), previews.getActive(), sound.getActive(), sender.getActive()), previews);
            });
        form.section("Conversations");
        form.button("Muted conversations…",
                () -> form.manageIds("Muted conversations", service::mutedPeers, service::setMuted,
                        this::show, "Mute", "Unmute"));
    }
}
