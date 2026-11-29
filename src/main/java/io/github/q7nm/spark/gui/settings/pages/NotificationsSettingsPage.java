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
        form.info("Changes are saved automatically. Desktop notifications use your operating system. Sound and visibility also depend on system notification permissions and settings.");
        boolean[] restoring={false};
        Runnable save=()->{
            if(restoring[0]||panel.closed||panel.busy||!panel.currentPage(previews))return;
            var next=new NotificationPreferences(enabled.getActive(),messages.getActive(),files.getActive(),
                    previews.getActive(),sound.getActive(),sender.getActive());
            if(next.equals(service.preferences()))return;
            panel.run(()->{
                try{service.configure(next);return true;}
                catch(Exception error){return false;}
            },saved->{
                if(saved){form.saved("Notification preferences saved.");return;}
                restoring[0]=true;
                try{
                    var actual=service.preferences();
                    enabled.setActive(actual.enabled());messages.setActive(actual.messageAlerts());
                    files.setActive(actual.fileAlerts());previews.setActive(actual.previews());
                    sound.setActive(actual.sound());sender.setActive(actual.sender());
                }finally{restoring[0]=false;}
                panel.status.setText("Could not save notification preferences.");
            });
        };
        // A switch's default state handler finishes before autosave disables the page.
        boolean[] queued={false};
        for(var control:new org.gnome.gtk.Switch[]{enabled,messages,files,sender,previews,sound})
            control.onNotify("active",ignored->{
                if(restoring[0]||queued[0])return;
                queued[0]=true;
                org.gnome.glib.GLib.idleAdd(org.gnome.glib.GLib.PRIORITY_DEFAULT_IDLE,()->{
                    queued[0]=false;save.run();return false;
                });
            });
        form.section("Conversations");
        form.button("Muted conversations…",() -> form.manageIds("Muted conversations",service::mutedPeers,service::setMuted,
                this::show,"Mute","Unmute"));
    }
}
