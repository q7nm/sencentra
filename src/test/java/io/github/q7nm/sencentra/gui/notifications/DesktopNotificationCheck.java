package io.github.q7nm.sencentra.gui.notifications;

import java.io.ByteArrayInputStream;
import java.util.Arrays;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

import io.github.q7nm.sencentra.app.notifications.NotificationNotice;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.gui.widgets.AvatarImages;

public final class DesktopNotificationCheck {

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    public static void run() throws Exception {
        check(DesktopNotifications.senderTitle("Alice", "a".repeat(64)).equals("Alice"), "Sender title");
        check(DesktopNotifications.senderTitle("a".repeat(64), "a".repeat(64)).equals("Unknown sender"),
                "Raw ID leaked");
        check(DesktopNotifications.senderTitle(null, "a".repeat(64)).equals("Unknown sender"), "Unknown sender");
        check(AvatarImages.initial("алексей").equals("А"), "Cyrillic initial");
        check(AvatarImages.initial(null).equals("?"), "Missing initial");
        byte[] fallback = AvatarImages.render(null, "Alice", "peer-a");
        byte[] repeated = AvatarImages.render(null, "Alice", "peer-a");
        check(Arrays.equals(fallback, repeated), "Stable generated avatar");
        ImageCompression.validateProfileAvatar(fallback);
        checkRound(fallback);
        byte[] photo = AvatarImages.render(fallback, "Bob", "peer-b");
        checkRound(photo);
        byte[] malformed = AvatarImages.render(new byte[] { 1, 2, 3 }, "Alice", "peer-a");
        check(Arrays.equals(fallback, malformed), "Invalid photo fallback");
        byte[] pcm = NotificationSound.chime();
        check(pcm.length == 5760, "Bounded sound length");
        check(pcm[0] == 0 && pcm[1] == 0 && !Arrays.equals(pcm, new byte[pcm.length]), "Sound contains signal");
        check(DesktopNotifications.platform("Windows 11").equals("windows"), "Windows backend");
        check(DesktopNotifications.platform("Mac OS X").equals("mac"), "macOS backend");
        check(DesktopNotifications.platform("Darwin").equals("mac"), "Darwin not Windows");
        check(DesktopNotifications.platform("Linux").equals("linux"), "Linux backend");
        var notice = new NotificationNotice("a".repeat(64), "photo", NotificationNotice.Kind.FILE_OFFER,
                "Photo · Vacation", false);
        check(DesktopNotifications.notificationBody(notice, true, "New attachment").equals("Photo · Vacation"),
                "Photo body duplicated type");
        check(DesktopNotifications.notificationBody(notice, false, "New attachment").equals("New attachment"),
                "Disabled preview exposed text");
        check(DesktopNotifications.clean("x\n\u001by").equals("x  y"), "control stripping");
        check(DesktopNotifications.clean("😀".repeat(121)).equals("😀".repeat(120) + "…"), "Unicode preview bound");
        check(LinuxNotifications.escapeBody("<b>&").equals("&lt;b&gt;&amp;"), "notification markup escaped");
        check(MacNotifications.literal("a\"b\\c").equals("\"a\\\"b\\\\c\""), "AppleScript literal escaping");
    }

    private static void checkRound(byte[] png) throws Exception {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(png))) {
            var reader = ImageIO.getImageReaders(stream).next();
            try {
                reader.setInput(stream, true, true);
                var image = reader.read(0);
                try {
                    check(image.getWidth() == 128 && image.getHeight() == 128, "Avatar dimensions");
                    check((image.getRGB(0, 0) >>> 24) == 0 && (image.getRGB(127, 127) >>> 24) == 0,
                            "Transparent circular corners");
                    check((image.getRGB(64, 64) >>> 24) == 255, "Opaque avatar center");
                } finally {
                    image.flush();
                }
            } finally {
                reader.dispose();
            }
        }
    }
}
