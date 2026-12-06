package io.github.q7nm.sencentra.gui.notifications;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.notifications.NotificationNotice;
import io.github.q7nm.sencentra.app.notifications.NotificationService;
import io.github.q7nm.sencentra.gui.widgets.AvatarImages;

public final class DesktopNotifications implements AutoCloseable {

    interface Backend extends AutoCloseable {

        void show(String title, String body, byte[] avatar) throws Throwable;

        default void close() {
        }
    }

    private final NotificationService policy;
    private final NodeRuntime runtime;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(16), task -> {
                Thread thread = new Thread(task, "sencentra-desktop-notifications");
                thread.setDaemon(true);
                return thread;
            });
    private final AtomicBoolean closed = new AtomicBoolean();
    private Backend backend;
    private final NotificationSound sound = new NotificationSound();
    private boolean reported;

    public DesktopNotifications(NodeRuntime runtime) {
        this.runtime = runtime;
        this.policy = runtime.getNotificationService();
    }

    public void offer(NotificationNotice notice) {
        if (closed.get())
            return;
        try {
            worker.execute(() -> {
                if (closed.get())
                    return;
                var prefs = policy.preferences();
                if (!prefs.enabled() || policy.mutedPeers().contains(notice.peerId())
                        || notice.kind() == NotificationNotice.Kind.MESSAGE && !prefs.messageAlerts()
                        || notice.kind() == NotificationNotice.Kind.FILE_OFFER && !prefs.fileAlerts())
                    return;
                String type = notice.kind() == NotificationNotice.Kind.MESSAGE ? "New message" : "New attachment";
                String body = notificationBody(notice, prefs.previews(), type);
                byte[] avatar = null;
                byte[] original = null;
                try {
                    String os = platform(System.getProperty("os.name", ""));
                    String title = type;
                    if (prefs.sender()) {
                        String name = null;
                        try {
                            name = runtime.getPeerLabel(notice.peerId());
                        } catch (Exception ignored) {
                        }
                        title = senderTitle(name, notice.peerId());
                        if ("linux".equals(os)) {
                            original = runtime.getCachedPeerProfile(notice.peerId())
                                    .map(profile -> Objects.requireNonNull(profile).avatar()).orElse(null);
                            try {
                                avatar = AvatarImages.render(original, "Unknown sender".equals(title) ? null : title,
                                        notice.peerId());
                            } catch (IOException | RuntimeException ignored) {
                            }
                        }
                    } else if (type.equals(body)) {
                        body = "";
                    }
                    if (backend == null)
                        backend = create(System.getProperty("os.name", ""));
                    if (closed.get())
                        return;
                    var current = policy.preferences();
                    if (!current.enabled() || policy.mutedPeers().contains(notice.peerId())
                            || notice.kind() == NotificationNotice.Kind.MESSAGE && !current.messageAlerts()
                            || notice.kind() == NotificationNotice.Kind.FILE_OFFER && !current.fileAlerts())
                        return;
                    if (!current.sender()) {
                        title = type;
                        if (avatar != null)
                            Arrays.fill(avatar, (byte) 0);
                        avatar = null;
                    }
                    if (!current.previews())
                        body = type.equals(title) ? "" : type;
                    backend.show(title, body, avatar);
                    if (!closed.get() && notice.sound() && policy.preferences().sound()
                            && policy.preferences().enabled() && !policy.mutedPeers().contains(notice.peerId()))
                        sound.play(os);
                } catch (Throwable error) {
                    if (error instanceof VirtualMachineError fatal)
                        throw fatal;
                    if (!reported) {
                        reported = true;
                        System.err.println("[sencentra] Desktop notification unavailable");
                    }
                } finally {
                    if (avatar != null)
                        Arrays.fill(avatar, (byte) 0);
                    if (original != null)
                        Arrays.fill(original, (byte) 0);
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    static String notificationBody(NotificationNotice notice, boolean previews, String fallback) {
        if (previews && notice.preview() != null && !notice.preview().isBlank())
            return clean(notice.preview());
        return fallback;
    }

    static String senderTitle(String label, String peer) {
        String name = label == null ? "" : clean(label);
        return name.isBlank() || name.equals(peer) || name.matches("[0-9a-fA-F]{64}") ? "Unknown sender" : name;
    }

    static String clean(String text) {
        String safe = text.replaceAll("[\\p{Cc}\\p{Cf}]", " ").strip();
        int length = safe.codePointCount(0, safe.length());
        return length <= 120 ? safe : safe.substring(0, safe.offsetByCodePoints(0, 120)) + "…";
    }

    static String platform(String name) {
        String os = name.toLowerCase(Locale.ROOT);
        if (os.contains("mac") || os.contains("darwin"))
            return "mac";
        if (os.contains("win"))
            return "windows";
        return "linux";
    }

    private static Backend create(String os) throws Throwable {
        return switch (platform(os)) {
            case "windows" -> new WindowsNotifications();
            case "mac" -> new MacNotifications();
            default -> new LinuxNotifications();
        };
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true))
            return;
        worker.getQueue().clear();
        try {
            worker.execute(() -> {
                if (backend != null)
                    backend.close();
            });
        } catch (RejectedExecutionException ignored) {
        }
        worker.shutdown();
    }
}
