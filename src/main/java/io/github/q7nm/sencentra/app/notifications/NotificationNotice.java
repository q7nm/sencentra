package io.github.q7nm.sencentra.app.notifications;

public record NotificationNotice(String peerId, String messageId, Kind kind, String preview, boolean sound) {

    public enum Kind {

        MESSAGE, FILE_OFFER
    }
}
