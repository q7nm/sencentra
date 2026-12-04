package io.github.q7nm.sencentra.app.notifications;

public record NotificationPreferences(boolean enabled, boolean messageAlerts, boolean fileAlerts,
                                      boolean previews, boolean sound, boolean sender) {
    public NotificationPreferences(boolean enabled, boolean messageAlerts, boolean fileAlerts,
                                   boolean previews, boolean sound) {
        this(enabled,messageAlerts,fileAlerts,previews,sound,true);
    }

    public static NotificationPreferences defaults() {
        return new NotificationPreferences(true,true,true,false,false);
    }
}
