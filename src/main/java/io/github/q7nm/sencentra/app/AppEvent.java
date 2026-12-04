package io.github.q7nm.sencentra.app;

import io.github.q7nm.sencentra.app.notifications.NotificationNotice;
import io.github.q7nm.sencentra.messaging.model.ReceivedMessage;

public sealed interface AppEvent {

    record DirectoryChanged() implements AppEvent {
    }

    record ConversationsChanged() implements AppEvent {
    }

    record NetworkChanged() implements AppEvent {
    }

    record RoutesChanged() implements AppEvent {
    }

    record ProfileChanged() implements AppEvent {
    }

    record FileTransfersChanged() implements AppEvent {
    }

    record FileOperationsChanged() implements AppEvent {
    }

    record TypingChanged() implements AppEvent {
    }

    record MessageReceived(ReceivedMessage message) implements AppEvent {
    }

    record NotificationRequested(NotificationNotice notice) implements AppEvent {
    }

    record MessageDelivered(String messageId) implements AppEvent {
    }
}
