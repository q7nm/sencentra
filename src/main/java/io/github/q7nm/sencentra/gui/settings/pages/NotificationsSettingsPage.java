package io.github.q7nm.sencentra.gui.settings.pages;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import org.gnome.adw.SwitchRow;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.notifications.NotificationPreferences;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm;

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
        form.page(tr("Notifications"));
        form.section(tr("Delivery and previews"));
        var service = runtime.getNotificationService();
        var prefs = panel.notificationPreferences();
        var enabled = form.toggle(tr("Enable notifications"), prefs.enabled());
        var messages = form.toggle(tr("New messages"), prefs.messageAlerts());
        var files = form.toggle(tr("Incoming file offers"), prefs.fileAlerts());
        var sender = form.toggle(tr("Show sender name and avatar"), prefs.sender());
        var previews = form.toggle(tr("Show message previews (may expose text on screen)"), prefs.previews());
        var sound = form.toggle(tr("Play notification sound"), prefs.sound());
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
            panel.status.setText(tr("Could not save notification preferences."));
        });
        form.info(
                tr("Desktop notifications use your operating system. Sound and visibility also depend on system notification permissions and settings."));
        for (var control : new SwitchRow[] { enabled, messages, files, sender, previews, sound })
            control.onNotify("active", _ -> {
                if (restoring || panel.closed || !panel.currentPage(previews))
                    return;
                panel.saveNotificationPreferences(new NotificationPreferences(enabled.getActive(), messages.getActive(),
                        files.getActive(), previews.getActive(), sound.getActive(), sender.getActive()), previews);
            });
        form.section(tr("Conversations"));
        form.button(tr("Muted conversations…"),
                () -> form.manageIds(tr("Muted conversations"), service::mutedPeers, service::setMuted, tr("Mute"), tr("Unmute")));
    }
}
