package io.github.q7nm.spark.app.notifications;

import java.sql.SQLException;
import java.util.Set;

public interface NotificationApi {
    NotificationPreferences preferences();

    Set<String> mutedPeers();

    void configure(NotificationPreferences next) throws SQLException;

    void setMuted(String peerId, boolean value) throws SQLException;

    void setFocusedPeer(String peerId);
}
