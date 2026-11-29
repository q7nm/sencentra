package io.github.q7nm.spark.gui.notifications;

public final class DesktopNotificationCheck {
    private static void check(boolean value,String message) {
        if(!value)throw new AssertionError(message);
    }
    public static void run() {
        check(DesktopNotifications.senderTitle("Alice","a".repeat(64)).equals("SPARK · Alice"),"Sender title");
        check(DesktopNotifications.senderTitle("a".repeat(64),"a".repeat(64)).equals("SPARK · Unknown sender"),"Raw ID leaked");
        check(DesktopNotifications.senderTitle(null,"a".repeat(64)).equals("SPARK · Unknown sender"),"Unknown sender");
        check(DesktopNotifications.platform("Windows 11").equals("windows"),"Windows backend");
        check(DesktopNotifications.platform("Mac OS X").equals("mac"),"macOS backend");
        check(DesktopNotifications.platform("Darwin").equals("mac"),"Darwin not Windows");
        check(DesktopNotifications.platform("Linux").equals("linux"),"Linux backend");
        check(DesktopNotifications.clean("x\n\u001by").equals("x  y"),"control stripping");
        check(DesktopNotifications.clean("😀".repeat(121)).equals("😀".repeat(120)+"…"),"Unicode preview bound");
        check(LinuxNotifications.escapeBody("<b>&").equals("&lt;b&gt;&amp;"),"notification markup escaped");
        check(MacNotifications.literal("a\"b\\c").equals("\"a\\\"b\\\\c\""),"AppleScript literal escaping");
    }
}
