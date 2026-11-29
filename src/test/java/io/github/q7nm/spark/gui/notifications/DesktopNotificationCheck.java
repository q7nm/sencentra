package io.github.q7nm.spark.gui.notifications;

public final class DesktopNotificationCheck {
    private static void check(boolean value,String message) {
        if(!value)throw new AssertionError(message);
    }
    public static void run() throws Exception {
        check(DesktopNotifications.senderTitle("Alice","a".repeat(64)).equals("Alice"),"Sender title");
        check(DesktopNotifications.senderTitle("a".repeat(64),"a".repeat(64)).equals("Unknown sender"),"Raw ID leaked");
        check(DesktopNotifications.senderTitle(null,"a".repeat(64)).equals("Unknown sender"),"Unknown sender");
        check(io.github.q7nm.spark.gui.widgets.AvatarImages.initial("алексей").equals("А"),"Cyrillic initial");
        check(io.github.q7nm.spark.gui.widgets.AvatarImages.initial(null).equals("?"),"Missing initial");
        byte[] fallback=io.github.q7nm.spark.gui.widgets.AvatarImages.render(null,"Alice","peer-a");
        byte[] repeated=io.github.q7nm.spark.gui.widgets.AvatarImages.render(null,"Alice","peer-a");
        check(java.util.Arrays.equals(fallback,repeated),"Stable generated avatar");
        io.github.q7nm.spark.files.image.ImageCompression.validateProfileAvatar(fallback);
        checkRound(fallback);
        byte[] photo=io.github.q7nm.spark.gui.widgets.AvatarImages.render(fallback,"Bob","peer-b");
        checkRound(photo);
        byte[] malformed=io.github.q7nm.spark.gui.widgets.AvatarImages.render(new byte[]{1,2,3},"Alice","peer-a");
        check(java.util.Arrays.equals(fallback,malformed),"Invalid photo fallback");
        byte[] pcm=NotificationSound.chime();
        check(pcm.length==5760,"Bounded sound length");
        check(pcm[0]==0 && pcm[1]==0 && !java.util.Arrays.equals(pcm,new byte[pcm.length]),"Sound contains signal");
        check(DesktopNotifications.platform("Windows 11").equals("windows"),"Windows backend");
        check(DesktopNotifications.platform("Mac OS X").equals("mac"),"macOS backend");
        check(DesktopNotifications.platform("Darwin").equals("mac"),"Darwin not Windows");
        check(DesktopNotifications.platform("Linux").equals("linux"),"Linux backend");
        var notice=new io.github.q7nm.spark.app.notifications.NotificationNotice("a".repeat(64),"photo",
                io.github.q7nm.spark.app.notifications.NotificationNotice.Kind.FILE_OFFER,"Photo · Vacation",false);
        check(DesktopNotifications.notificationBody(notice,true,"New attachment").equals("Photo · Vacation"),"Photo body duplicated type");
        check(DesktopNotifications.notificationBody(notice,false,"New attachment").equals("New attachment"),"Disabled preview exposed text");
        check(DesktopNotifications.clean("x\n\u001by").equals("x  y"),"control stripping");
        check(DesktopNotifications.clean("😀".repeat(121)).equals("😀".repeat(120)+"…"),"Unicode preview bound");
        check(LinuxNotifications.escapeBody("<b>&").equals("&lt;b&gt;&amp;"),"notification markup escaped");
        check(MacNotifications.literal("a\"b\\c").equals("\"a\\\"b\\\\c\""),"AppleScript literal escaping");
    }

    private static void checkRound(byte[] png) throws Exception {
        try(var stream=new javax.imageio.stream.MemoryCacheImageInputStream(new java.io.ByteArrayInputStream(png))) {
            var reader=javax.imageio.ImageIO.getImageReaders(stream).next();
            try {
                reader.setInput(stream,true,true);
                var image=reader.read(0);
                try {
                    check(image.getWidth()==128 && image.getHeight()==128,"Avatar dimensions");
                    check((image.getRGB(0,0)>>>24)==0 && (image.getRGB(127,127)>>>24)==0,"Transparent circular corners");
                    check((image.getRGB(64,64)>>>24)==255,"Opaque avatar center");
                } finally { image.flush(); }
            } finally { reader.dispose(); }
        }
    }
}
