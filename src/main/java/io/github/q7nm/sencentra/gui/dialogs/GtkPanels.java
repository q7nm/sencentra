package io.github.q7nm.sencentra.gui.dialogs;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.clear;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.closeOnEscape;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.mouseBack;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.scroll;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.gnome.adw.Dialog;
import org.gnome.adw.HeaderBar;
import org.gnome.adw.NavigationPage;
import org.gnome.adw.NavigationSplitView;
import org.gnome.adw.NavigationView;
import org.gnome.adw.ToolbarView;
import org.gnome.glib.GLib;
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
import org.jspecify.annotations.Nullable;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.notifications.NotificationPreferences;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.gui.widgets.ToastFeedback;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.messaging.model.FileAttachment;
import io.github.q7nm.sencentra.peer.DirectoryEntry;

public final class GtkPanels {

    public record Jump(String peer, String label, String messageId) {
    }

    private final ApplicationWindow parent;
    private final NodeRuntime runtime;
    private final ExecutorService commands, reads;
    private final Runnable changed;
    private Panel active;
    private NotificationPreferences notificationDraft;
    private long notificationRevision;
    private Consumer<NotificationPreferences> notificationRollback = _ -> {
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

    private Panel open(String title, boolean settings, boolean compact, boolean chatNavigation, boolean adaptive) {
        if (active != null) {
            active.present();
            return null;
        }
        active = new Panel(title, settings, compact, chatNavigation, adaptive);
        if (!compact && !chatNavigation)
            active.present();
        return active;
    }

    public final class Panel {

        public final Window window;
        final @Nullable Dialog dialog;
        public Box body = new Box(Orientation.VERTICAL, 8);
        private NavigationSplitView settingsSplit;
        private NavigationView settingsNavigation;
        private @Nullable Box settingsSectionBody;
        private ToastFeedback settingsToasts;
        private Stack settingsPages;
        final NavigationView chatPages;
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

        Panel(String title, boolean settings, boolean compact, boolean chatNavigation, boolean adaptive) {
            chatPages = chatNavigation ? new NavigationView() : null;
            var nativePanel = adaptive ? new Dialog() : null;
            dialog = nativePanel;
            window = adaptive ? parent : new Window();

            if (nativePanel != null) {
                nativePanel.setTitle(title);
                nativePanel.setContentWidth(settings ? 920 : 480);
                if (settings)
                    nativePanel.setContentHeight(680);
            } else {
                window.setTitle(title);
                window.setTransientFor(parent);
                window.setDestroyWithParent(true);
                window.setModal(true);
                window.setDefaultSize(480, compact ? -1 : 560);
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
            status.setVisible(false);
            status.onNotify("label", _ -> status.setVisible(!status.getText().isBlank()));
            if (settings) {
                var inputGuard = new EventControllerLegacy();
                inputGuard.setPropagationPhase(PropagationPhase.CAPTURE);
                inputGuard.onEvent(event -> busy);
                nativeDialog().addController(inputGuard);
            }
            if (compact) {
                body.setMarginTop(20);
                body.setMarginBottom(16);
                body.setMarginStart(20);
                body.setMarginEnd(20);
                outer.append(body);
                outer.append(status);
                if (nativePanel != null) {
                    var toolbar = new ToolbarView();
                    toolbar.addTopBar(new HeaderBar());
                    toolbar.setContent(outer);
                    nativePanel.setChild(toolbar);
                } else
                    window.setChild(outer);
            } else {
                var contentScroll = scroll(body);
                if (settings) {
                    settingsPages = new Stack();
                    settingsPages.setVexpand(true);
                    settingsPages.setHexpand(true);
                    settingsPages.onNotify("transition-running", _ -> scheduleSettingsCleanup());
                    settingsScroll = contentScroll;
                    settingsPages.addNamed(contentScroll, "page0");
                    var settingsDialog = nativeDialog();
                    settingsSplit = SettingsLayout.create(settingsDialog, navigation, body, settingsPages,
                            contentScroll);
                    settingsNavigation = new NavigationView();
                    settingsNavigation.add(new NavigationPage(settingsSplit, tr("Settings")));
                    settingsNavigation.onPopped(_ -> {
                        if (settingsSectionBody != null) {
                            body = settingsSectionBody;
                            settingsSectionBody = null;
                            status.setText("");
                            settingsToasts.dismiss();
                        }
                    });
                    settingsToasts = new ToastFeedback();
                    outer.append(settingsToasts.wrap(settingsNavigation));
                    outer.append(status);
                    settingsDialog.setChild(outer);
                } else {
                    outer.append(contentScroll);
                    outer.append(status);
                    if (chatPages != null) {
                        var toolbar = new ToolbarView();
                        toolbar.addTopBar(new HeaderBar());
                        toolbar.setContent(outer);
                        chatPages.add(NavigationPage.withTag(toolbar, title, "settings"));
                        nativeDialog().setChild(chatPages);
                    } else if (nativePanel != null)
                        nativePanel.setChild(outer);
                    else
                        window.setChild(outer);
                }
            }
            if (nativePanel != null)
                nativePanel.onClosed(this::finishClose);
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
                if (settingsNavigation != null && settingsNavigation.pop())
                    return true;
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
            var nativePanel = dialog;
            if (nativePanel == null)
                window.present();
            else if (!nativePanel.getMapped())
                nativePanel.present(parent);
        }

        public void setBusy(boolean value) {
            busy = value;
            if (chatPages != null) {
                var page = chatPages.getVisiblePage();
                if (page != null)
                    page.setCanPop(!value);
            }
            if (settingsSectionBody != null) {
                var page = settingsNavigation.getVisiblePage();
                if (page != null)
                    page.setCanPop(!value);
            }
            if (settingsSplit != null) {
                var page = settingsSplit.getContent();
                if (page != null)
                    page.setCanPop(!value);
            }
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
                notificationRollback = _ -> {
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
            boolean openContent = settingsTitle != null || !parent.hasCssClass("sencentra-compact");
            if (settingsPages == null || settingsTitle == null || Objects.equals(settingsTitle, title))
                clear(body);
            else {
                settingsToasts.dismiss();
                body.setSensitive(false);
                Box nextBody = new Box(Orientation.VERTICAL, 8);
                ScrolledWindow next = scroll(nextBody);
                SettingsLayout.configurePage(nextBody, next);
                body = nextBody;
                settingsScroll = next;
                String name = "page" + (++settingsGeneration);
                settingsPages.addNamed(next, name);
                // When returning from the sidebar, the split view animates the whole page.
                boolean fromSidebar = settingsSplit.getCollapsed() && !settingsSplit.getShowContent();
                settingsPages.setVisibleChildFull(name,
                        fromSidebar ? StackTransitionType.NONE : StackTransitionType.SLIDE_LEFT);
                scheduleSettingsCleanup();
            }
            settingsTitle = title;
            if (settingsSplit != null) {
                var content = settingsSplit.getContent();
                if (content != null)
                    content.setTitle(title);
                if (openContent)
                    settingsSplit.setShowContent(true);
            }
        }

        public void openSettingsSubpage(String title) {
            settingsSectionBody = body;
            body = new Box(Orientation.VERTICAL, 8);
            var contents = scroll(body);
            SettingsLayout.configurePage(body, contents);
            var toolbar = new ToolbarView();
            toolbar.addTopBar(new HeaderBar());
            toolbar.setContent(contents);
            status.setText("");
            settingsToasts.dismiss();
            settingsNavigation.push(new NavigationPage(toolbar, title));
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
            return belongsToPage(widget, body);
        }

        private boolean belongsToPage(Widget widget, @Nullable Box page) {
            for (Widget node = widget; node != null; node = node.getParent())
                if (node == page)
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
            }
        }

        public <T> void run(Callable<T> action, Consumer<T> done) {
            stageOn(commands, call(action), done, () -> {
            });
        }

        public <T> void run(Callable<T> action, Consumer<T> done, Runnable failed) {
            stageOn(commands, call(action), done, () -> {
            }, failed);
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
            stageOn(executor, action, done, cleanup, () -> {
            });
        }

        private <T> void stageOn(ExecutorService executor, Supplier<? extends CompletionStage<T>> action,
                Consumer<T> done, Runnable cleanup, Runnable failed) {
            if (busy || closed) {
                cleanup.run();
                failed.run();
                return;
            }
            Widget focus = settingsPages == null ? null : nativeDialog().getFocus();
            setBusy(true);
            long generation = ++operationGeneration;
            if (settingsPages == null) {
                body.setSensitive(false);
                navigation.setSensitive(false);
                status.setText(tr("Working…"));
            } else {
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
                                .whenComplete((value, error) -> finish(error, () -> done.accept(value), failed, focus));
                    } catch (Exception error) {
                        finish(error, () -> {
                        }, failed, focus);
                    } finally {
                        cleanup.run();
                    }
                });
            } catch (RuntimeException error) {
                cleanup.run();
                finish(error, () -> {
                }, failed, focus);
            }
        }

        private void restoreSettingsFocus(Widget focus) {
            if (focus != null && !closed && !busy && focus.getMapped() && currentPage(focus) && !focus.hasFocus())
                focus.grabFocus();
        }

        private void finish(Throwable error, Runnable done, Runnable failed, Widget focus) {
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                if (closed)
                    return false;
                boolean wasLocked = !body.getSensitive();
                setBusy(false);
                if (wasLocked)
                    body.setSensitive(true);
                if (!navigation.getSensitive())
                    navigation.setSensitive(true);
                if (error != null) {
                    failed.run();
                    status.setText(tr("Operation failed. Check input, availability and permissions."));
                } else {
                    status.setText("");
                    try {
                        done.run();
                    } catch (RuntimeException e) {
                        status.setText(tr("Could not display result."));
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
                if (closed || (!currentPage(anchor) && !belongsToPage(anchor, settingsSectionBody)))
                    return false;
                poll.run();
                return true;
            });
        }

        private <T> void finishBackground(Widget anchor, long expected, @Nullable T value, @Nullable Throwable error,
                Consumer<T> render, Runnable unavailable) {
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
        Panel panel = open(tr("Add contact"), false, true, false, true);
        if (panel == null)
            return;
        panel.onDismiss = dismissed;
        new AddContactDialog(panel, runtime, reads, saved).show();
    }

    public @Nullable Panel openSettings() {
        return open(tr("Settings"), true, false, false, true);
    }

    public void profile() {
        Panel panel = open(tr("Your profile"), false, true, false, true);
        if (panel != null)
            new ProfileEditor(panel, runtime, changed).show();
    }

    public void contact(String peer) {
        Panel panel = open(tr("Chat settings"), false, false, true, true);
        if (panel != null)
            new ChatSettingsDialog(panel, runtime, reads, peer, changed).show();
    }

    public void forward(ConversationMessage message) {
        boolean adaptive = parent.hasCssClass("sencentra-compact");
        Panel panel = open(tr("Forward message"), false, true, false, adaptive);
        if (panel != null) {
            if (!adaptive) {
                panel.window.setResizable(true);
                panel.window.setDefaultSize(480, 560);
            }
            new ForwardDialog(panel, runtime, reads, message, changed).show();
            panel.present();
        }
    }

    public static boolean previewable(FileAttachment file) {
        return file != null && file.localCopyAvailable() && (file.outgoing() || file.delivered()) && file.size() > 0
                && file.size() <= ImageCompression.MAX_INPUT_BYTES
                && ("image/png".equals(file.mediaType()) || "image/jpeg".equals(file.mediaType()));
    }

    public void preview(ConversationMessage message, Runnable export) {
        if (!previewable(message.attachment()))
            return;
        if (active != null) {
            active.present();
            return;
        }
        Panel panel = new Panel(tr("Image preview"), false, false, false, parent.hasCssClass("sencentra-compact"));
        active = panel;
        new ImageViewer(panel, runtime.getFileOperations(), message, export).show();
    }
}
