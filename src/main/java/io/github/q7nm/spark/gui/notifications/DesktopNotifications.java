package io.github.q7nm.spark.gui.notifications;

import io.github.q7nm.spark.app.notifications.NotificationNotice;
import io.github.q7nm.spark.app.notifications.NotificationService;
import java.util.Locale;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public final class DesktopNotifications implements AutoCloseable {
    interface Backend extends AutoCloseable {
        void show(String title,String body,boolean sound) throws Throwable;
        default void close() {}
    }

    private final NotificationService policy;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(16),task -> {
                Thread thread=new Thread(task,"spark-desktop-notifications");
                thread.setDaemon(true);
                return thread;
            });
    private final AtomicBoolean closed=new AtomicBoolean();
    private Backend backend;
    private boolean reported;

    public DesktopNotifications(NotificationService policy) { this.policy=policy; }

    public void offer(NotificationNotice notice) {
        if(closed.get())return;
        try {
            worker.execute(() -> {
                if(closed.get())return;
                var prefs=policy.preferences();
                if(!prefs.enabled() || policy.mutedPeers().contains(notice.peerId())
                        || notice.kind()==NotificationNotice.Kind.MESSAGE && !prefs.messageAlerts()
                        || notice.kind()==NotificationNotice.Kind.FILE_OFFER && !prefs.fileAlerts())return;
                String body=notice.kind()==NotificationNotice.Kind.MESSAGE ? "New message" : "Incoming file offer";
                if(prefs.previews() && notice.preview()!=null && !notice.preview().isBlank())
                    body += ": "+clean(notice.preview());
                try {
                    if(backend==null)backend=create(System.getProperty("os.name",""));
                    backend.show("SPARK",body,notice.sound()&&prefs.sound());
                } catch(Throwable error) {
                    if(error instanceof VirtualMachineError fatal)throw fatal;
                    if(!reported){reported=true;System.err.println("[spark] Desktop notification unavailable");}
                }
            });
        } catch(RejectedExecutionException ignored) {}
    }

    static String clean(String text) {
        String safe=text.replaceAll("[\\p{Cc}\\p{Cf}]"," ").strip();
        int length=safe.codePointCount(0,safe.length());
        return length<=120?safe:safe.substring(0,safe.offsetByCodePoints(0,120))+"…";
    }

    static String platform(String name) {
        String os=name.toLowerCase(Locale.ROOT);
        if(os.contains("mac")||os.contains("darwin"))return "mac";
        if(os.contains("win"))return "windows";
        return "linux";
    }

    private static Backend create(String os) throws Throwable {
        return switch(platform(os)) {
            case "windows" -> new WindowsNotifications();
            case "mac" -> new MacNotifications();
            default -> new LinuxNotifications();
        };
    }

    @Override public void close() {
        if(!closed.compareAndSet(false,true))return;
        worker.getQueue().clear();
        try { worker.execute(() -> { if(backend!=null)backend.close(); }); }
        catch(RejectedExecutionException ignored) {}
        worker.shutdown();
    }
}
