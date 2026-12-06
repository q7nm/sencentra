package io.github.q7nm.sencentra.app.notifications;

import io.github.q7nm.sencentra.messaging.model.ReceivedMessage;
import io.github.q7nm.sencentra.gui.notifications.DesktopNotificationCheck;
import io.github.q7nm.sencentra.messaging.model.ReceivedFileOffer;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;
import java.nio.file.*;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public final class NotificationCheck {

        private static final String PEER = "a".repeat(64), OTHER = "b".repeat(64);

        private static void check(boolean value, String message) {
                if (!value)
                        throw new AssertionError(message);
        }

        public static void main(String[] args) throws Exception {
                Path root = Files.createTempDirectory("sencentra-notification-check-");
                try {
                        var database = new DatabaseManager(root.resolve("sencentra.db"));
                        database.initialize();
                        var settings = new SettingsStorage(database);
                        var clock = new AtomicLong();
                        var service = new NotificationService(settings, clock::get);
                        var message = new ReceivedMessage("m", PEER, "private message", 1);
                        var other = new ReceivedMessage("n", OTHER, "other", 1);
                        var file = new ReceivedFileOffer("f", PEER, "private.jpg", "caption");
                        check(service.preferences().equals(NotificationPreferences.defaults()), "Defaults");
                        var first = service.incomingMessage(message).orElseThrow();
                        check(first.preview() == null && !first.sound() && first.peerId().equals(PEER),
                                        "Default leaked preview");
                        check(service.incomingFile(file).orElseThrow().preview() == null, "File name leaked");
                        service.setMuted(PEER, true);
                        check(service.incomingMessage(message).isEmpty() && service.incomingFile(file).isEmpty(),
                                        "Mute ignored");
                        check(service.incomingMessage(other).isPresent(), "Mute affected other chat");
                        service.setFocusedPeer(OTHER);
                        check(service.incomingMessage(other).isEmpty(), "Focused peer notified");
                        service.setFocusedPeer(null);
                        service.setMuted(PEER, false);
                        service.configure(new NotificationPreferences(true, true, false, true, true));
                        var preview = service
                                        .incomingMessage(new ReceivedMessage("long", PEER, "a".repeat(121) + "\u001b",
                                                        1))
                                        .orElseThrow();
                        check(preview.preview().equals("a".repeat(120) + "…") && preview.sound(),
                                        "Preview limit or sound");
                        check(service.incomingFile(file).isEmpty(), "File preference ignored");
                        service.setMuted(OTHER, true);
                        var restored = new NotificationService(settings, clock::get);
                        check(restored.preferences().equals(service.preferences())
                                        && restored.mutedPeers().contains(OTHER),
                                        "Settings not persisted");
                        check(restored.incomingMessage(other).isEmpty(), "Mute not persisted");
                        restored.configure(new NotificationPreferences(false, true, true, true, true));
                        check(restored.incomingMessage(message).isEmpty() && restored.incomingFile(file).isEmpty(),
                                        "Global off ignored");
                        restored.configure(new NotificationPreferences(true, false, true, true, false));
                        check(restored.incomingMessage(message).isEmpty(), "Message toggle ignored");
                        for (int i = 0; i < 10; i++)
                                check(restored.incomingFile(file).isPresent(), "Premature burst limit");
                        check(restored.incomingFile(file).isEmpty(), "Burst not bounded");
                        clock.addAndGet(TimeUnit.SECONDS.toNanos(10));
                        check(restored.incomingFile(file).isPresent(), "Burst did not recover");
                        settings.saveSetting("notification_preferences", "1:11100");
                        var obsolete = new NotificationService(settings, clock::get);
                        check(!obsolete.preferences().enabled() && !obsolete.preferences().sender()
                                        && !obsolete.preferences().previews(),
                                        "Obsolete five-bit preferences accepted");
                        settings.saveSetting("notification_preferences", "2:111001");
                        check(!new NotificationService(settings, clock::get).preferences().enabled(),
                                        "Obsolete version 2 accepted");
                        obsolete.configure(new NotificationPreferences(true, true, true, false, false, true));
                        check("1:111001".equals(settings.findSetting("notification_preferences").orElseThrow()),
                                        "Notification format is not v1");
                        var named = new NotificationService(settings, clock::get);
                        check(named.preferences().sender() && !named.preferences().previews(),
                                        "Sender visibility not independent");
                        check(named.incomingMessage(message).orElseThrow().preview() == null,
                                        "Named notification leaked text");
                        named.configure(new NotificationPreferences(true, true, true, true, false, false));
                        var anonymousPreview = new NotificationService(settings, clock::get);
                        check(anonymousPreview.preferences().previews() && !anonymousPreview.preferences().sender(),
                                        "Anonymous preview preferences did not persist independently");
                        check("private message"
                                        .equals(anonymousPreview.incomingMessage(message).orElseThrow().preview()),
                                        "Enabled preview lost after restart with sender hidden");
                        var photo = new ReceivedFileOffer("p", PEER, "private-compressed.png", "Vacation", true);
                        check("Photo · Vacation".equals(anonymousPreview.incomingFile(photo).orElseThrow().preview()),
                                        "Photo notification exposes internal filename or loses caption");
                        check("File · private.jpg · caption"
                                        .equals(anonymousPreview.incomingFile(file).orElseThrow().preview()),
                                        "Document notification format");
                        anonymousPreview.configure(new NotificationPreferences(true, true, true, false, false, false));
                        check(anonymousPreview.incomingFile(photo).orElseThrow().preview() == null,
                                        "Photo preview leaked");
                        check(new NotificationService(settings, clock::get).incomingMessage(message).orElseThrow()
                                        .preview() == null,
                                        "Disabling previews did not persist");
                        settings.saveSetting("notification_preferences", "invalid");
                        check(!new NotificationService(settings, clock::get).preferences().enabled(),
                                        "Invalid settings failed open");
                        check(!settings.findAllSettings().values().contains("private message"), "Preview persisted");
                        DesktopNotificationCheck.run();
                        System.out.println(
                                        "Sencentra portable notification policy, privacy and persistence checks passed");
                } finally {
                        try (var paths = Files.walk(root)) {
                                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(p);
                        }
                }
        }
}
