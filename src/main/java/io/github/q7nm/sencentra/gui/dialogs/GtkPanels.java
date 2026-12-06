package io.github.q7nm.sencentra.gui.dialogs;

import org.jspecify.annotations.Nullable;
import io.github.q7nm.sencentra.gui.settings.GtkSettings;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsLayout;
import io.github.q7nm.sencentra.gui.widgets.ToastFeedback;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.messaging.model.FileAttachment;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.clear;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.closeOnEscape;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.mouseBack;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.scroll;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.notifications.NotificationPreferences;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.peer.DirectoryEntry;
import org.gnome.glib.GLib;
import org.gnome.adw.Dialog;
import org.gnome.adw.HeaderBar;
import org.gnome.adw.NavigationSplitView;
import org.gnome.adw.ToolbarView;
import org.gnome.gtk.ApplicationWindow;
import org.gnome.gtk.Box;
import org.gnome.gtk.EventControllerLegacy;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PropagationPhase;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Stack;
import org.gnome.gtk.StackTransitionType;
import org.gnome.gtk.Widget;
import org.gnome.gtk.Window;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public final class GtkPanels {
    public record Jump(String peer, String label, String messageId) {
    }

    private final ApplicationWindow parent;
    private final NodeRuntime runtime;
    private final ExecutorService commands, reads;
    private final Runnable changed;
    private Panel active;
    // GTK-thread state shared across reopening the settings window.
    private NotificationPreferences notificationDraft;
    private long notificationRevision;
    private Consumer<NotificationPreferences> notificationRollback = ignored -> {
    };

    public GtkPanels(ApplicationWindow parent, NodeRuntime runtime, ExecutorService commands, ExecutorService reads,
            Runnable changed) {
        this.parent = parent;
        this.runtime = runtime;
        this.commands = commands;
        this.reads = reads;
        this.changed = changed;
    }

    public boolean isOpen() {
        return active != null;
    }

    private Panel open(String title, boolean settings) {
        return open(title, settings, false);
    }

    private Panel open(String title, boolean settings, boolean compact) {
        return open(title, settings, compact, false, false);
    }

    private Panel open(String title, boolean settings, boolean compact, boolean chatNavigation, boolean adaptive) {
        if (active != null) {
            active.present();
            return null;
        }
        active = new Panel(title, settings, compact, chatNavigation, adaptive);
        if (!compact)
            active.present();
        return active;
    }

    public final class Panel {
        public final Window window;
        private final Dialog dialog;
        public Box body = new Box(Orientation.VERTICAL, 8);
        private NavigationSplitView settingsSplit;
        private ToastFeedback settingsToasts;
        private Stack settingsPages;
        final Stack chatPages;
        private ScrolledWindow settingsScroll;
        private long settingsGeneration;
        private String settingsTitle;
        public final Label status = label("");
        public final Box navigation = new Box(Orientation.VERTICAL, 4);
        public boolean closed, busy;
        private boolean backgroundPending;
        private long operationGeneration;
        Runnable onDismiss = () -> {
        };
        BooleanSupplier mouseNavigateBack = () -> false;

        Panel(String title, boolean settings, boolean compact) {
            this(title, settings, compact, false, false);
        }

        Panel(String title, boolean settings, boolean compact, boolean chatNavigation, boolean adaptive) {
            chatPages = chatNavigation ? new Stack() : null;
            dialog = adaptive ? new Dialog() : null;
            window = adaptive ? parent : settings ? new org.gnome.adw.Window() : new Window();
            FormFields.install(window);
            body.addCssClass("sencentra-dialog");
            if (dialog != null) {
                dialog.setTitle(title);
                dialog.setContentWidth(480);
            } else {
                window.setTitle(title);
                window.setTransientFor(parent);
                window.setDestroyWithParent(true);
                window.setModal(true);
                window.setDefaultSize(settings ? 920 : 480, compact ? -1 : settings ? 680 : 560);
                if (compact)
                    window.setResizable(false);
            }
            body.setMarginTop(14);
            body.setMarginBottom(14);
            body.setMarginStart(14);
            body.setMarginEnd(14);
            Box outer = new Box(Orientation.VERTICAL, 6);
            status.setMarginStart(14);
            status.setMarginEnd(14);
            status.setMarginBottom(10);
            status.addCssClass("dim-label");
            if (settings) {
                // Reserve a normal text line even when no persistent message is shown.
                status.setText(" ");
                status.onNotify("label", ignored -> {
                    if (status.getText().isEmpty())
                        status.setText(" ");
                });
                var inputGuard = new EventControllerLegacy();
                inputGuard.setPropagationPhase(PropagationPhase.CAPTURE);
                inputGuard.onEvent(event -> busy);
                window.addController(inputGuard);
            } else {
                status.setVisible(false);
                status.onNotify("label", ignored -> status.setVisible(!status.getText().isBlank()));
            }
            if (compact) {
                body.setMarginTop(20);
                body.setMarginBottom(16);
                body.setMarginStart(20);
                body.setMarginEnd(20);
                outer.append(body);
                outer.append(status);
                if (dialog != null) {
                    var toolbar = new ToolbarView();
                    toolbar.addTopBar(new HeaderBar());
                    toolbar.setContent(outer);
                    dialog.setChild(toolbar);
                } else
                    window.setChild(outer);
            } else {
                var contentScroll = scroll(body);
                if (settings) {
                    settingsPages = new Stack();
                    settingsPages.setVexpand(true);
                    settingsPages.setHexpand(true);
                    settingsPages.setTransitionType(StackTransitionType.CROSSFADE);
                    settingsPages.onNotify("transition-running", ignored -> scheduleSettingsCleanup());
                    settingsScroll = contentScroll;
                    settingsPages.addNamed(contentScroll, "page0");
                    settingsToasts = new ToastFeedback();
                    outer.append(settingsToasts.wrap(settingsPages));
                    outer.append(status);
                    var settingsWindow = (org.gnome.adw.Window) window;
                    settingsSplit = SettingsLayout.create(settingsWindow, navigation, body, outer, contentScroll);
                    settingsWindow.setContent(settingsSplit);
                } else {
                    outer.append(contentScroll);
                    outer.append(status);
                    if (chatPages != null) {
                        chatPages.setHexpand(true);
                        chatPages.setVexpand(true);
                        chatPages.setHhomogeneous(false);
                        chatPages.setVhomogeneous(false);
                        chatPages.addNamed(outer, "settings");
                        chatPages.setVisibleChildName("settings");
                        window.setChild(chatPages);
                    } else
                        window.setChild(outer);
                }
            }
            if (dialog != null)
                dialog.onClosed(this::finishClose);
            else {
                window.onCloseRequest(() -> {
                    if (busy)
                        return true;
                    finishClose();
                    return false;
                });
                closeOnEscape(window);
            }
            mouseBack(dialog != null ? dialog : window, () -> {
                if (closed || busy)
                    return false;
                if (window instanceof org.gnome.adw.Window adw && adw.getVisibleDialog() != null)
                    return false;
                if (dialog != null && window instanceof org.gnome.adw.ApplicationWindow adw
                        && adw.getVisibleDialog() != dialog)
                    return false;
                if (settingsSplit != null && settingsSplit.getCollapsed() && settingsSplit.getShowContent()) {
                    settingsSplit.setShowContent(false);
                    return true;
                }
                return mouseNavigateBack.getAsBoolean();
            });
        }

        Dialog nativeDialog() {
            return Objects.requireNonNull(dialog);
        }

        void present() {
            if (closed)
                return;
            if (dialog == null)
                window.present();
            else if (!dialog.getMapped())
                dialog.present(parent);
        }

        public void setBusy(boolean value) {
            busy = value;
            if (dialog != null)
                dialog.setCanClose(!value);
        }

        private void finishClose() {
            if (closed)
                return;
            closed = true;
            if (settingsToasts != null)
                settingsToasts.dismiss();
            if (active == this) {
                active = null;
                notificationRollback = ignored -> {
                };
            }
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                onDismiss.run();
                return false;
            });
        }

        public void toast(String message) {
            if (!closed && settingsToasts != null)
                settingsToasts.show(message);
        }

        public void beginSettingsPage(String title) {
            if (settingsSplit != null) {
                if (!Objects.equals(settingsTitle, title))
                    settingsToasts.dismiss();
                var content = settingsSplit.getContent();
                if (content != null)
                    content.setTitle(title);
                settingsSplit.setShowContent(true);
            }
            if (settingsPages == null || settingsTitle == null || Objects.equals(settingsTitle, title)) {
                clear(body);
                settingsTitle = title;
                return;
            }
            body.setSensitive(false);
            Box nextBody = new Box(Orientation.VERTICAL, 8);
            nextBody.addCssClass("sencentra-dialog");
            ScrolledWindow next = scroll(nextBody);
            SettingsLayout.configurePage(nextBody, next);
            body = nextBody;
            settingsScroll = next;
            settingsTitle = title;
            String name = "page" + (++settingsGeneration);
            settingsPages.addNamed(next, name);
            settingsPages.setVisibleChildName(name);
            scheduleSettingsCleanup();
        }

        private void scheduleSettingsCleanup() {
            if (closed || settingsPages == null || settingsPages.getTransitionRunning())
                return;
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                if (!closed && !settingsPages.getTransitionRunning()) {
                    for (Widget child = settingsPages.getFirstChild(); child != null;) {
                        Widget next = child.getNextSibling();
                        if (child != settingsScroll)
                            settingsPages.remove(child);
                        child = next;
                    }
                }
                return false;
            });
        }

        public boolean currentPage(Widget widget) {
            if (widget.getRoot() == null)
                return false;
            if (settingsPages == null)
                return true;
            for (Widget node = widget; node != null; node = node.getParent())
                if (node == body)
                    return true;
            return false;
        }

        public NotificationPreferences notificationPreferences() {
            return notificationDraft == null ? runtime.getNotificationService().preferences() : notificationDraft;
        }

        public void onNotificationSaveFailure(Consumer<NotificationPreferences> render) {
            notificationRollback = Objects.requireNonNull(render);
        }

        public void saveNotificationPreferences(NotificationPreferences next, Widget anchor) {
            if (closed || next.equals(notificationPreferences()))
                return;
            notificationDraft = next;
            long revision = ++notificationRevision;
            try {
                commands.execute(() -> {
                    boolean saved;
                    try {
                        runtime.getNotificationService().configure(next);
                        saved = true;
                    } catch (Exception error) {
                        saved = false;
                    }
                    boolean result = saved;
                    GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                        finishNotificationSave(revision, result, anchor);
                        return false;
                    });
                });
            } catch (RuntimeException error) {
                finishNotificationSave(revision, false, anchor);
            }
        }

        private void finishNotificationSave(long revision, boolean saved, Widget anchor) {
            if (revision != notificationRevision)
                return;
            notificationDraft = null;
            if (!saved)
                notificationRollback.accept(runtime.getNotificationService().preferences());
            else if (!closed && !busy && currentPage(anchor)) {
                if ("Could not save notification preferences.".equals(status.getText()))
                    status.setText("");
                toast("Notification preferences saved.");
            }
        }

        public <T> void run(Callable<T> action, Consumer<T> done) {
            stageOn(commands, call(action), done, () -> {
            });
        }

        public <T> void read(Callable<T> action, Consumer<T> done) {
            stageOn(reads, call(action), done, () -> {
            });
        }

        public <T> void readStage(Supplier<? extends CompletionStage<T>> action, Consumer<T> done) {
            stageOn(reads, action, done, () -> {
            });
        }

        private <T> Supplier<CompletionStage<T>> call(Callable<T> action) {
            return () -> {
                try {
                    return CompletableFuture.completedFuture(action.call());
                } catch (Exception error) {
                    return CompletableFuture.failedFuture(error);
                }
            };
        }

        public <T> void stage(Supplier<? extends CompletionStage<T>> action, Consumer<T> done) {
            stage(action, done, () -> {
            });
        }

        public <T> void stage(Supplier<? extends CompletionStage<T>> action, Consumer<T> done, Runnable cleanup) {
            stageOn(commands, action, done, cleanup);
        }

        private <T> void stageOn(ExecutorService executor, Supplier<? extends CompletionStage<T>> action,
                Consumer<T> done, Runnable cleanup) {
            if (busy || closed) {
                cleanup.run();
                return;
            }
            Widget focus = settingsPages == null ? null : window.getFocus();
            setBusy(true);
            long generation = ++operationGeneration;
            if (settingsPages == null) {
                body.setSensitive(false);
                navigation.setSensitive(false);
                status.setText("Working…");
            } else {
                // Short operations must not flash the whole form disabled.
                // Input is blocked immediately by the capture controller and busy guards.
                GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 180, () -> {
                    if (!closed && busy && generation == operationGeneration) {
                        body.setSensitive(false);
                        navigation.setSensitive(false);
                    }
                    return false;
                });
            }
            try {
                executor.execute(() -> {
                    try {
                        Objects.requireNonNull(action.get())
                                .whenComplete((value, error) -> finish(value, error, done, focus));
                    } catch (Exception error) {
                        finishError(focus);
                    } finally {
                        cleanup.run();
                    }
                });
            } catch (RuntimeException error) {
                cleanup.run();
                finishError(focus);
            }
        }

        private void restoreSettingsFocus(Widget focus) {
            if (focus != null && !closed && !busy && focus.getMapped() && currentPage(focus) && !focus.hasFocus())
                focus.grabFocus();
        }

        private void finishError(Widget focus) {
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                if (closed)
                    return false;
                boolean wasLocked = !body.getSensitive();
                setBusy(false);
                if (wasLocked)
                    body.setSensitive(true);
                if (!navigation.getSensitive())
                    navigation.setSensitive(true);
                status.setText("Operation failed. Check input, availability and permissions.");
                if (wasLocked)
                    restoreSettingsFocus(focus);
                return false;
            });
        }

        private <T> void finish(T value, Throwable error, Consumer<T> done, Widget focus) {
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                if (closed)
                    return false;
                boolean wasLocked = !body.getSensitive();
                setBusy(false);
                if (wasLocked)
                    body.setSensitive(true);
                if (!navigation.getSensitive())
                    navigation.setSensitive(true);
                if (error != null)
                    status.setText("Operation failed. Check input, availability and permissions.");
                else {
                    status.setText("");
                    try {
                        done.accept(value);
                    } catch (RuntimeException e) {
                        status.setText("Could not display result.");
                    }
                }
                if (wasLocked)
                    restoreSettingsFocus(focus);
                return false;
            });
        }

        public <T> void watchValue(Widget anchor, int interval, Callable<T> read, Consumer<T> render,
                Runnable unavailable) {
            watch(anchor, interval, () -> {
                try {
                    return CompletableFuture.completedFuture(read.call());
                } catch (Exception error) {
                    return CompletableFuture.failedFuture(error);
                }
            }, render, unavailable);
        }

        public <T> void watch(Widget anchor, int interval, Supplier<? extends CompletionStage<T>> read,
                Consumer<T> render, Runnable unavailable) {
            Runnable poll = () -> {
                if (closed || busy || backgroundPending || !currentPage(anchor))
                    return;
                backgroundPending = true;
                long expected = operationGeneration;
                try {
                    reads.execute(() -> {
                        try {
                            Objects.requireNonNull(read.get()).whenComplete((value, error) -> finishBackground(anchor,
                                    expected, value, error, render, unavailable));
                        } catch (Exception error) {
                            finishBackground(anchor, expected, null, error, render, unavailable);
                        }
                    });
                } catch (RuntimeException error) {
                    finishBackground(anchor, expected, null, error, render, unavailable);
                }
            };
            poll.run();
            GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, interval, () -> {
                if (closed || !currentPage(anchor))
                    return false;
                poll.run();
                return true;
            });
        }

        private <T> void finishBackground(Widget anchor, long expected, @Nullable T value, @Nullable Throwable error,
                Consumer<T> render,
                Runnable unavailable) {
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                backgroundPending = false;
                if (!closed && !busy && expected == operationGeneration && currentPage(anchor)) {
                    if (error != null || value == null)
                        unavailable.run();
                    else {
                        try {
                            render.accept(value);
                        } catch (RuntimeException failure) {
                            unavailable.run();
                        }
                    }
                }
                return false;
            });
        }

        public void close() {
            if (dialog != null)
                dialog.close();
            else
                window.close();
        }
    }

    public void addContact(Consumer<DirectoryEntry> saved, Runnable dismissed) {
        Panel panel = open("Add contact", false, true, false, true);
        if (panel == null)
            return;
        panel.onDismiss = dismissed;
        new AddContactDialog(panel, runtime, reads, saved).show();
    }

    public void settings() {
        Panel panel = open("Settings", true);
        if (panel != null)
            new GtkSettings(panel, runtime, changed).show();
    }

    public void profile() {
        Panel panel = open("Your profile", false, true, false, true);
        if (panel != null)
            new ProfileEditor(panel, runtime, changed).show();
    }

    public void contact(String peer) {
        Panel panel = open("Chat settings", false, false, true, false);
        if (panel != null)
            new ChatSettingsDialog(panel, runtime, reads, peer, changed).show();
    }

    public void forward(ConversationMessage message) {
        Panel panel = open("Forward message", false, true);
        if (panel != null) {
            panel.window.setResizable(true);
            panel.window.setDefaultSize(480, 560);
            new ForwardDialog(panel, runtime, reads, message, changed).show();
            panel.window.present();
        }
    }

    public static boolean previewable(FileAttachment file) {
        return file != null && file.localCopyAvailable() && (file.outgoing() || file.delivered())
                && file.size() > 0 && file.size() <= ImageCompression.MAX_INPUT_BYTES
                && ("image/png".equals(file.mediaType()) || "image/jpeg".equals(file.mediaType()));
    }

    public void preview(ConversationMessage message, Runnable export) {
        if (!previewable(message.attachment()))
            return;
        if (active != null) {
            active.present();
            return;
        }
        Panel panel = new Panel("Image preview", false, false);
        active = panel;
        new ImageViewer(panel, runtime.getFileOperations(), message, export).show();
    }
}
