package io.github.q7nm.spark.gui.settings.pages;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.app.notifications.NotificationPreferences;
import io.github.q7nm.spark.gui.settings.widgets.SettingsForm;




public final class NotificationsSettingsPage {
    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;

    public NotificationsSettingsPage(SettingsForm form) {
        this.form=form;this.panel=form.panel();this.runtime=form.runtime();
    }

    public void show() {
        form.page("Notifications");
        form.section("Delivery and previews");
        var service = runtime.getNotificationService();
        var prefs = service.preferences();
        var enabled = form.toggle("Enable notifications",prefs.enabled());
        var messages = form.toggle("New messages",prefs.messageAlerts());
        var files = form.toggle("Incoming file offers",prefs.fileAlerts());
        var sender = form.toggle("Show sender name and avatar",prefs.sender());
        var previews = form.toggle("Show message previews (may expose text on screen)",prefs.previews());
        var sound = form.toggle("Play notification sound",prefs.sound());
        form.info("Desktop notifications use your operating system. Sound and visibility also depend on system notification permissions and settings.");
        form.button("Save notifications",() -> {
            var next = new NotificationPreferences(enabled.getActive(),messages.getActive(),files.getActive(),previews.getActive(),sound.getActive(),sender.getActive());
            panel.run(() -> { service.configure(next); return null; },ignored -> form.saved("Notification preferences saved."));
        });
        form.section("Conversations");
        form.button("Muted conversations…",() -> form.manageIds("Muted conversations",service::mutedPeers,service::setMuted,
                this::show,"Mute","Unmute"));
    }
}
