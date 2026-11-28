package io.github.q7nm.spark.app.notifications;

public record NotificationPreferences(boolean enabled, boolean messageAlerts, boolean fileAlerts,
                                      boolean previews, boolean sound) {
    public static NotificationPreferences defaults() {
        return new NotificationPreferences(true,true,true,false,false);
    }
}
