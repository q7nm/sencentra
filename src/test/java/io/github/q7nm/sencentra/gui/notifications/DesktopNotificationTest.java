package io.github.q7nm.sencentra.gui.notifications;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.util.Arrays;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.q7nm.sencentra.app.notifications.NotificationNotice;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.gui.widgets.AvatarImages;

@Tag("component")
@Tag("notifications")
@Timeout(180)
final class DesktopNotificationTest {

    @Test
    void rendersAndValidatesNotificationAvatars() throws Exception {
        assertTrue(DesktopNotifications.senderTitle("Alice", "a".repeat(64)).equals("Alice"), "Sender title");
        assertTrue(DesktopNotifications.senderTitle("a".repeat(64), "a".repeat(64)).equals("Unknown sender"),
                "Raw ID leaked");
        assertTrue(DesktopNotifications.senderTitle(null, "a".repeat(64)).equals("Unknown sender"), "Unknown sender");
        assertTrue(AvatarImages.initial("алексей").equals("А"), "Cyrillic initial");
        assertTrue(AvatarImages.initial(null).equals("?"), "Missing initial");
        byte[] fallback = AvatarImages.render(null, "Alice", "peer-a");
        byte[] repeated = AvatarImages.render(null, "Alice", "peer-a");
        assertTrue(Arrays.equals(fallback, repeated), "Stable generated avatar");
        ImageCompression.validateProfileAvatar(fallback);
        checkRound(fallback);
        byte[] photo = AvatarImages.render(fallback, "Bob", "peer-b");
        checkRound(photo);
        byte[] malformed = AvatarImages.render(new byte[] { 1, 2, 3 }, "Alice", "peer-a");
        assertTrue(Arrays.equals(fallback, malformed), "Invalid photo fallback");
        byte[] pcm = NotificationSound.chime();
        assertTrue(pcm.length == 5760, "Bounded sound length");
        assertTrue(pcm[0] == 0 && pcm[1] == 0 && !Arrays.equals(pcm, new byte[pcm.length]), "Sound contains signal");
        assertTrue(DesktopNotifications.platform("Windows 11").equals("windows"), "Windows backend");
        assertTrue(DesktopNotifications.platform("Mac OS X").equals("mac"), "macOS backend");
        assertTrue(DesktopNotifications.platform("Darwin").equals("mac"), "Darwin not Windows");
        assertTrue(DesktopNotifications.platform("Linux").equals("linux"), "Linux backend");
        var notice = new NotificationNotice("a".repeat(64), "photo", NotificationNotice.Kind.FILE_OFFER,
                "Photo · Vacation", false);
        assertTrue(DesktopNotifications.notificationBody(notice, true, "New attachment").equals("Photo · Vacation"),
                "Photo body duplicated type");
        assertTrue(DesktopNotifications.notificationBody(notice, false, "New attachment").equals("New attachment"),
                "Disabled preview exposed text");
        assertTrue(DesktopNotifications.clean("x\n\u001by").equals("x  y"), "control stripping");
        assertTrue(DesktopNotifications.clean("😀".repeat(121)).equals("😀".repeat(120) + "…"),
                "Unicode preview bound");
        assertTrue(LinuxNotifications.escapeBody("<b>&").equals("&lt;b&gt;&amp;"), "notification markup escaped");
        assertTrue(MacNotifications.literal("a\"b\\c").equals("\"a\\\"b\\\\c\""), "AppleScript literal escaping");
    }

    private static void checkRound(byte[] png) throws Exception {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(png))) {
            var reader = ImageIO.getImageReaders(stream).next();
            try {
                reader.setInput(stream, true, true);
                var image = reader.read(0);
                try {
                    assertTrue(image.getWidth() == 128 && image.getHeight() == 128, "Avatar dimensions");
                    assertTrue((image.getRGB(0, 0) >>> 24) == 0 && (image.getRGB(127, 127) >>> 24) == 0,
                            "Transparent circular corners");
                    assertTrue((image.getRGB(64, 64) >>> 24) == 255, "Opaque avatar center");
                } finally {
                    image.flush();
                }
            } finally {
                reader.dispose();
            }
        }
    }
}
