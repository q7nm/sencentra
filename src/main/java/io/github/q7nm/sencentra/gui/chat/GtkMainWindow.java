package io.github.q7nm.sencentra.gui.chat;

import static io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.ALL;
import static io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.HISTORY;
import static io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.HISTORY_WINDOW;
import static io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.NETWORK;
import static io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.OPERATIONS;
import static io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.PROFILE;
import static io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.SIDEBAR;
import static io.github.q7nm.sencentra.gui.chat.MessageText.preview;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.mouseBack;
import static io.github.q7nm.sencentra.i18n.Translations.tr;
import static io.github.q7nm.sencentra.i18n.Translations.trc;

import java.lang.foreign.Arena;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.gnome.adw.ApplicationWindow;
import org.gnome.adw.Breakpoint;
import org.gnome.adw.BreakpointCondition;
import org.gnome.adw.HeaderBar;
import org.gnome.adw.NavigationPage;
import org.gnome.adw.NavigationSplitView;
import org.gnome.adw.ToolbarView;
import org.gnome.gdk.Gdk;
import org.gnome.gdk.InputSource;
import org.gnome.gdk.KeyEvent;
import org.gnome.gdk.KeyMatch;
import org.gnome.gdk.ModifierType;
import org.gnome.gdk.Monitor;
import org.gnome.gdk.Rectangle;
import org.gnome.glib.GLib;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Entry;
import org.gnome.gtk.EventControllerKey;
import org.gnome.gtk.EventControllerLegacy;
import org.gnome.gtk.Label;
import org.gnome.gtk.MenuButton;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Paned;
import org.gnome.gtk.PropagationPhase;
import org.gnome.gtk.Stack;
import org.gnome.gtk.StackTransitionType;
import org.gnome.gtk.TextIter;
import org.gnome.gtk.TextView;
import org.javagi.base.Out;

import org.jspecify.annotations.Nullable;

import io.github.q7nm.sencentra.app.AppEvent;
import io.github.q7nm.sencentra.app.FileOperations;
import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.config.preferences.AppearanceTheme;
import io.github.q7nm.sencentra.gui.GuiWorkers;
import io.github.q7nm.sencentra.gui.chat.ChatDrafts.Draft;
import io.github.q7nm.sencentra.gui.chat.ChatSidebar.Row;
import io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.HistoryRequest;
import io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.Mode;
import io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.ProfileSnapshot;
import io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.Request;
import io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.SidebarRequest;
import io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.SidebarSnapshot;
import io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.Snapshot;
import io.github.q7nm.sencentra.gui.dialogs.ApplicationMenu;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.notifications.DesktopNotifications;
import io.github.q7nm.sencentra.gui.settings.GtkSettings;
import io.github.q7nm.sencentra.gui.widgets.GtkMotion;
import io.github.q7nm.sencentra.gui.widgets.GtkWidgets;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.ToastFeedback;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.messaging.model.HistoryWindow;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

public final class GtkMainWindow {

    public record Session(NodeRuntime runtime, String nodeId, String profileName, int port, AppearanceTheme theme,
            @Nullable WindowState windowState) {
    }

    public record WindowState(int width, int height, boolean maximized) {

        private static final String KEY = "gtk_main_window";

        public static @Nullable WindowState load() {
            try {
                var saved = new SettingsStorage(new DatabaseManager()).findSetting(KEY);
                if (saved.isPresent()) {
                    String[] fields = saved.get().split(" ");
                    if (fields.length == 3 && ("true".equals(fields[2]) || "false".equals(fields[2]))) {
                        int width = Integer.parseInt(fields[0]), height = Integer.parseInt(fields[1]);
                        if (width > 0 && height > 0)
                            return new WindowState(width, height, Boolean.parseBoolean(fields[2]));
                    }
                }
            } catch (SQLException | IllegalArgumentException error) {
                System.err.println("[sencentra] Could not restore window state: " + error.getMessage());
            }
            return null;
        }

        private void save() {
            try {
                new SettingsStorage(new DatabaseManager()).saveSetting(KEY, width + " " + height + " " + maximized);
            } catch (SQLException | RuntimeException error) {
                System.err.println("[sencentra] Could not save window state: " + error.getMessage());
            }
        }
    }

    private static final int PAGE_SIZE = 50;
    private static final int HISTORY_STEP = 50;

    private final ApplicationWindow window;
    private final ToolbarView toolbar;
    private final HeaderBar header;
    private final Session session;
    private final NodeRuntime runtime;
    private final ExecutorService commands, queries;
    private final GtkPanels panels;
    private final DesktopNotifications notifications;
    private final ConversationActivity activity;
    private final ChatSidebar sidebar = new ChatSidebar();
    private final ChatRefresh refreshCoordinator;
    private final GlobalSearchPage globalSearch, localSearch;
    private final Stack chatHeaders = new Stack(), chatPages = new Stack();
    private final NavigationSplitView compactNavigation = new NavigationSplitView();
    private final Button backToChats = new Button();
    private boolean compact, touchInput;
    private @Nullable WindowState closingWindow;
    private int lastWindowWidth, lastWindowHeight;
    private final ChatHeader chatHeader = new ChatHeader();
    private final ChatRouteIndicator chatRoute;
    private final Button peerDetails = chatHeader.profile;
    private final Button searchChat = chatHeader.search;
    private String highlightedMessage;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ChatHistory historyView;
    private final ToastFeedback toasts = new ToastFeedback();
    private final ChatHistory.Actions attachmentActions = new ChatHistory.Actions() {

        public void restoreFocus() {
            restoreComposerFocus();
        }

        public boolean available(ConversationMessage message) {
            return current(message) && !attachments.busy() && !confirmationOpen && !panels.isOpen() && !closed.get();
        }

        public void reply(ConversationMessage message) {
            chooseReply(message);
        }

        public void edit(ConversationMessage message) {
            chooseEdit(message);
        }

        public void forward(ConversationMessage message) {
            panels.forward(message);
        }

        public void preview(ConversationMessage message) {
            panels.preview(message, () -> attachments.chooseExport(message));
        }

        public void export(ConversationMessage message) {
            attachments.chooseExport(message);
        }

        public void fileAction(Supplier<? extends FileOperations.Operation<?>> operation, String text) {
            GtkMainWindow.this.fileAction(operation, text);
        }

        public void confirmFile(String prompt, Supplier<? extends FileOperations.Operation<?>> operation, String text) {
            GtkMainWindow.this.confirmFile(prompt, operation, text);
        }

        public void delete(ConversationMessage message) {
            chooseDelete(message);
        }

        public void jumpToReply(ConversationMessage message) {
            if (available(message) && message.replyToMessageId() != null)
                jumpTo(new GtkPanels.Jump(message.peerId(), selectedLabel, message.replyToMessageId()));
        }

        public void retry(ConversationMessage message) {
            perform(() -> runtime.getChatService().retryText(message.peerId(), message.messageId()),
                    tr("Message queued for retry."), () -> {
                    });
        }
    };
    private final Label status = new Label("");
    private final Entry search = sidebar.search;
    private final Button chats = sidebar.chats;
    private final Button contacts = sidebar.contacts;
    private final Button archive = sidebar.archive;
    private final ChatComposer chatComposer = new ChatComposer();
    private final TextView composer = chatComposer.field;
    private final Button send = chatComposer.send, sendFile = chatComposer.attach, cancelContext = chatComposer.cancel;
    private final ChatAttachments attachments;
    private final Label peerProfileStatus = chatHeader.status;
    private final Label typing = chatHeader.typing;
    private final Label actionStatus = new Label("");
    private final ChatDrafts drafts = new ChatDrafts();
    private String replyId, editId, originalDraft, description = "";
    private boolean confirmationOpen;
    private boolean actionPending, textSubmissionPending, programmaticChange;
    private long lastInput, composerRevision;
    private boolean latestEditPending;
    private Mode mode = Mode.CHATS;
    private int sidebarLimit = PAGE_SIZE;
    private long sidebarGeneration;
    private boolean sidebarPrefetchFailed;
    private String historyAnchor, historyFallback;
    private int historyNewerCount;
    private boolean historyPrefetchFailed;
    private String selected;
    private String selectedLabel;
    private int failedAreas;
    private long selectionGeneration;
    private Runnable unsubscribe = () -> {
    };
    private SidebarSnapshot lastSidebar;
    private SidebarRequest lastSidebarRequest;
    private HistoryWindow lastHistory;
    private HistoryRequest lastHistoryRequest;
    private List<FileOperations.Snapshot> lastOperations = List.of();

    public GtkMainWindow(ApplicationWindow window, ToolbarView toolbar, HeaderBar header, Session session,
            GuiWorkers workers) {
        this.window = window;
        this.toolbar = toolbar;
        this.header = header;
        this.session = session;
        this.runtime = session.runtime();
        this.commands = workers.commands();
        this.queries = workers.queries();
        this.refreshCoordinator = new ChatRefresh(closed, queries, new ChatSnapshotLoader(runtime, session.nodeId()),
                batch -> {
                    if ((batch & HISTORY) != 0)
                        pinReadingWindow();
                    return request();
                }, this::request, this::completeRefresh);
        this.attachments = new ChatAttachments(window, runtime, workers.media(), closed, composer,
                new ChatAttachments.Host() {

                    public boolean canAttach() {
                        return GtkMainWindow.this.canAttach();
                    }

                    public String peer() {
                        return selected;
                    }

                    public String replyId() {
                        return replyId;
                    }

                    public String caption() {
                        return composeText();
                    }

                    public boolean current(ConversationMessage message) {
                        return GtkMainWindow.this.current(message);
                    }

                    public boolean actionPending() {
                        return actionPending;
                    }

                    public void changed() {
                        updateComposer();
                    }

                    public void error(String message) {
                        showActionError(message);
                    }

                    public void restoreFocus() {
                        restoreComposerFocus();
                    }

                    public void queue(String peer, Supplier<? extends CompletionStage<?>> enqueue) {
                        queueAttachment(peer, enqueue);
                    }

                    public void fileAction(Supplier<? extends FileOperations.Operation<?>> operation, String message) {
                        GtkMainWindow.this.fileAction(operation, message);
                    }
                });
        this.chatRoute = new ChatRouteIndicator(runtime, workers.observations(), closed, chatHeader.connection,
                sidebar);
        this.panels = new GtkPanels(window, runtime, commands, workers.dialogs(), this::refresh);
        this.globalSearch = new GlobalSearchPage(runtime, workers.search(), closed, this::closeGlobalSearch,
                this::jumpTo, row -> select(row),
                () -> !actionPending && !attachments.busy() && !confirmationOpen && !panels.isOpen());
        this.localSearch = new GlobalSearchPage(runtime, workers.search(), closed, this::closeLocalSearch, target -> {
            closeLocalSearch();
            jumpTo(target);
        }, row -> {
        }, () -> !actionPending && !attachments.busy() && !confirmationOpen && !panels.isOpen(), true);
        this.notifications = new DesktopNotifications(runtime);
        this.activity = new ConversationActivity(runtime, commands, closed, () -> selected, typing,
                sidebar::updateTyping);
        workers.afterCommands(() -> {
            try {
                activity.stopTypingOnWorker();
            } finally {
                var state = closingWindow;
                if (state != null && !state.equals(session.windowState()))
                    state.save();
            }
        });
        this.historyView = new ChatHistory(closed, attachmentActions, runtime.getFileOperations());
    }

    private void rememberWindowSize() {
        if (window.isMaximized())
            return;
        var width = new Out<>(0);
        var height = new Out<>(0);
        window.getDefaultSize(width, height);
        var w = width.get();
        var h = height.get();
        if (w != null && h != null && w > 0 && h > 0) {
            lastWindowWidth = w;
            lastWindowHeight = h;
        }
    }

    static boolean matchesShortcut(EventControllerKey controller, int key, ModifierType... modifiers) {
        return controller.getCurrentEvent() instanceof KeyEvent event && event.matches(key, modifiers) != KeyMatch.NONE;
    }

    private boolean constrainInitialSize(Monitor monitor) {
        try (var arena = Arena.ofConfined()) {
            var geometry = new Rectangle(arena);
            monitor.getGeometry(geometry);
            if (geometry.readWidth() <= 0 || geometry.readHeight() <= 0)
                return false;
            int width = Math.min(lastWindowWidth, geometry.readWidth());
            int height = Math.min(lastWindowHeight, geometry.readHeight());
            if (lastWindowWidth != width || lastWindowHeight != height) {
                lastWindowWidth = width;
                lastWindowHeight = height;
                window.setDefaultSize(width, height);
            }
            return true;
        }
    }

    private void restoreWindowSize() {
        var state = session.windowState();
        lastWindowWidth = state == null ? 1080 : state.width();
        lastWindowHeight = state == null ? 720 : state.height();
        window.setDefaultSize(lastWindowWidth, lastWindowHeight);
        var monitors = window.getDisplay().getMonitors();
        if (!(monitors.getNItems() == 1 && monitors.getItem(0) instanceof Monitor monitor
                && constrainInitialSize(monitor))) {
            var restored = new AtomicBoolean();
            window.onRealize(() -> {
                var surface = window.getSurface();
                if (surface != null)
                    surface.onEnterMonitor(entered -> {
                        if (!closed.get() && !restored.get() && constrainInitialSize(entered))
                            restored.set(true);
                    });
            });
        }
        window.onNotify("default-width", _ -> rememberWindowSize());
        window.onNotify("default-height", _ -> rememberWindowSize());
        window.onNotify("maximized", _ -> rememberWindowSize());
        if (state != null && state.maximized())
            window.maximize();
    }

    public void show() {
        restoreWindowSize();
        Paned root = new Paned(Orientation.HORIZONTAL);

        var menu = ApplicationMenu.install(window, header, () -> {
            var panel = panels.openSettings();
            if (panel != null)
                new GtkSettings(panel, runtime, this::refresh).show();
        }, () -> !closed.get() && !actionPending && !attachments.busy() && !confirmationOpen && !panels.isOpen());
        sidebar.build(window, session.profileName(), () -> {
            if (!actionPending && !attachments.busy() && !confirmationOpen)
                panels.profile();
        }, this::openGlobalSearch, window::close, this::navigateBack, globalSearch);
        root.setStartChild(sidebar.widget());

        ChatStyle.install(window);
        Box chat = new Box(Orientation.VERTICAL, 6);
        chat.setHexpand(true);
        chatHeaders.setTransitionType(StackTransitionType.CROSSFADE);
        chatHeaders.setVhomogeneous(false);
        chatHeaders.addNamed(chatHeader.widget(), "chat");
        chatHeaders.addNamed(localSearch.header(), "search");
        chatHeaders.setVisibleChildName("chat");
        chatHeaders.setVisible(false);
        chat.append(chatHeaders);
        Box conversation = new Box(Orientation.VERTICAL, 6);
        conversation.setVexpand(true);
        conversation.addCssClass("sencentra-chat-drop");
        attachments.installFileDrop(conversation);
        chatPages.setVexpand(true);
        chatPages.setHexpand(true);
        chatPages.addNamed(conversation, "chat");
        chatPages.addNamed(localSearch.widget(), "search");
        chatPages.setVisibleChildName("chat");
        typing.onNotify("visible", _ -> UiUpdates.visible(peerProfileStatus,
                !typing.getVisible() && !peerProfileStatus.getText().isBlank()));
        peerDetails.onClicked(() -> {
            if (selected != null && !actionPending && !attachments.busy())
                panels.contact(selected);
        });
        searchChat.onClicked(this::openLocalSearch);
        conversation.append(toasts.wrap(historyView.panel()));
        historyView.latestAction(() -> {
            if (selected == null || actionPending || attachments.busy() || confirmationOpen)
                return;
            latestHistory(selected);
            refresh(HISTORY);
        });
        historyView.widget().getVadjustment().onNotify("value", _ -> {
            if (!refreshCoordinator.loading() && !historyView.scrollPending())
                historyPrefetchFailed = false;
        });
        status.setWrap(true);
        UiUpdates.visible(status, false);
        conversation.append(status);
        actionStatus.setWrap(true);
        UiUpdates.visible(actionStatus, false);
        actionStatus.addCssClass("error");
        conversation.append(actionStatus);
        conversation.append(chatComposer.widget());
        peerDetails.setFocusOnClick(false);
        searchChat.setFocusOnClick(false);
        send.onClicked(this::submit);
        sendFile.onClicked(attachments::chooseFile);
        cancelContext.onClicked(() -> {
            cancelAction();
            focusComposer();
        });
        composer.getBuffer().onChanged(() -> {
            composerRevision++;
            if (!programmaticChange) {
                if (selected != null && editId == null && composeText().isBlank() && drafts.remove(selected))
                    refresh(SIDEBAR);
                lastInput = System.nanoTime();
                updateTyping();
            }
            updateComposer();
        });
        EventControllerKey keys = new EventControllerKey();
        keys.setPropagationPhase(PropagationPhase.CAPTURE);
        keys.onKeyPressed((key, code, modifiers) -> {
            if (matchesShortcut(keys, Gdk.KEY_v, ModifierType.CONTROL_MASK) && attachments.pasteImage())
                return true;
            if (key == 0xff1b && (replyId != null || editId != null) && !actionPending && !attachments.busy()
                    && !confirmationOpen) {
                cancelAction();
                return true;
            }
            if (key == 0xff52 && !modifiers.contains(ModifierType.SHIFT_MASK)
                    && !modifiers.contains(ModifierType.CONTROL_MASK) && !modifiers.contains(ModifierType.ALT_MASK)
                    && !modifiers.contains(ModifierType.SUPER_MASK) && editLatest())
                return true;
            if ((key == 0xff0d || key == 0xff8d) && !modifiers.contains(ModifierType.SHIFT_MASK)
                    && !modifiers.contains(ModifierType.CONTROL_MASK) && !modifiers.contains(ModifierType.ALT_MASK)) {
                submit();
                return true;
            }
            return false;
        });
        composer.addController(keys);
        refreshCoordinator.startFilePolling();
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 500, () -> {
            if (closed.get())
                return false;
            updateTyping();
            updateConversationActivity();
            chatRoute.tick();
            prefetchSidebar();
            return true;
        });
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 10000, () -> {
            if (closed.get())
                return false;
            prioritizeProfiles();
            return true;
        });
        updateComposer();
        chat.append(chatPages);
        root.setEndChild(chat);
        root.setResizeStartChild(false);
        root.setResizeEndChild(true);
        root.setShrinkStartChild(false);
        root.setShrinkEndChild(false);
        root.setWideHandle(true);
        root.setPosition(320);
        toolbar.setContent(root);
        installCompactNavigation(root, chat, menu);
        var inputSource = new EventControllerLegacy();
        inputSource.setPropagationPhase(PropagationPhase.CAPTURE);
        inputSource.onEvent(event -> {
            if (event != null) {
                switch (event.getEventType()) {
                    case TOUCH_BEGIN -> touchInput = true;
                    case BUTTON_PRESS -> {
                        var device = event.getDevice();
                        touchInput = event.getPointerEmulated()
                                || device != null && device.getSource() == InputSource.TOUCHSCREEN;
                    }
                    case KEY_PRESS -> touchInput = false;
                    default -> {
                    }
                }
            }
            return false;
        });
        window.addController(inputSource);
        EventControllerKey searchKeys = new EventControllerKey();
        searchKeys.setPropagationPhase(PropagationPhase.CAPTURE);
        searchKeys.onKeyPressed((key, code, modifiers) -> {
            var popover = menu.getPopover();
            if (window.getVisibleDialog() != null || (popover != null && popover.getVisible()))
                return false;
            if (key == 0xff1b)
                return historyView.dismissMenu() || navigateBack();
            if (!actionPending && !attachments.busy() && !confirmationOpen && !panels.isOpen()) {
                if (matchesShortcut(searchKeys, Gdk.KEY_F, ModifierType.CONTROL_MASK, ModifierType.SHIFT_MASK)) {
                    if (selected == null)
                        return false;
                    openLocalSearch();
                    return true;
                }
                if (matchesShortcut(searchKeys, Gdk.KEY_f, ModifierType.CONTROL_MASK)) {
                    openGlobalSearch();
                    return true;
                }
            }
            return false;
        });
        window.addController(searchKeys);
        mouseBack(window, this::navigateBack);

        chats.onClicked(() -> switchMode(Mode.CHATS));
        contacts.onClicked(() -> switchMode(Mode.CONTACTS));
        archive.onClicked(() -> switchMode(Mode.ARCHIVE));
        sidebar.addContact.onClicked(this::openAddContact);
        search.onChanged(() -> {
            if (mode == Mode.CONTACTS) {
                resetSidebarWindow();
                refresh(SIDEBAR);
            }
        });
        sidebar.onHorizontalSwipe(right -> {
            if (closed.get() || actionPending || attachments.busy() || confirmationOpen || panels.isOpen()
                    || window.getVisibleDialog() != null || historyView.menuOpen() || localSearch.isOpen()
                    || globalSearch.isOpen())
                return;
            if (mode == Mode.ARCHIVE) {
                if (right)
                    navigateBack();
            } else if (right && mode == Mode.CONTACTS) {
                switchMode(Mode.CHATS);
            } else if (!right && mode == Mode.CHATS) {
                switchMode(Mode.CONTACTS);
            }
        });
        sidebar.onScroll(() -> {
            if (!refreshCoordinator.loading())
                sidebarPrefetchFailed = false;
        });
        window.onNotify("is-active", _ -> {
            if (!window.isActive() && !historyView.menuOpen())
                historyView.clearSelections();
        });
        window.onCloseRequest(() -> {
            rememberWindowSize();
            if (lastWindowWidth > 0 && lastWindowHeight > 0)
                closingWindow = new WindowState(lastWindowWidth, lastWindowHeight, window.isMaximized());
            globalSearch.close();
            localSearch.close();
            stopTyping();
            activity.clearFocus();
            closed.set(true);
            historyView.clearPhotos();
            unsubscribe.run();
            notifications.close();
            return false;
        });
        unsubscribe = runtime.subscribe(event -> {
            if (event instanceof AppEvent.NotificationRequested notice)
                notifications.offer(notice.notice());
            if (event instanceof AppEvent.TypingChanged) {
                activity.requestTypingWork();
            }
            if (event instanceof AppEvent.RoutesChanged || event instanceof AppEvent.NetworkChanged) {
                chatRoute.invalidate();
            }
            if (event instanceof AppEvent.ConversationsChanged)
                invalidate(SIDEBAR | HISTORY);
            if (event instanceof AppEvent.DirectoryChanged || event instanceof AppEvent.ProfileChanged)
                invalidate(SIDEBAR | PROFILE);
            if (event instanceof AppEvent.NetworkChanged)
                invalidate(NETWORK);
            if (event instanceof AppEvent.FileTransfersChanged)
                refreshCoordinator.invalidateFiles(SIDEBAR | HISTORY | OPERATIONS);
            if (event instanceof AppEvent.FileOperationsChanged)
                refreshCoordinator.invalidateFiles(OPERATIONS);
        });
        switchMode(Mode.CHATS);
    }

    private void installCompactNavigation(Paned wide, Box chat, MenuButton menu) {
        var listPage = new NavigationPage();
        listPage.setTitle(trc("sidebar", "Chats"));
        var chatPage = new NavigationPage();
        chatPage.setTitle(tr("Conversation"));
        chatPage.onShown(this::restoreComposerFocus);
        compactNavigation.setSidebar(listPage);
        compactNavigation.setContent(chatPage);
        compactNavigation.setCollapsed(true);
        backToChats.setChild(SencentraIcons.create(SencentraIcons.Kind.LEFT));
        backToChats.setTooltipText(tr("Back to chats"));
        backToChats.addCssClass("flat");
        backToChats.addCssClass("sencentra-touch-target");
        menu.addCssClass("sencentra-touch-target");
        backToChats.setVisible(false);
        backToChats.onClicked(this::navigateBack);
        header.packStart(backToChats);
        compactNavigation.onNotify("show-content", _ -> {
            boolean showing = compact && compactNavigation.getShowContent();
            backToChats.setVisible(showing);
            if (compact && !showing && selected != null)
                closeConversation();
        });

        int[] dividerPosition = { wide.getPosition() };
        int[] dividerBounds = { -1, -1 };
        boolean[] restorePending = { false };
        Runnable restoreDivider = () -> {
            if (compact || closed.get() || restorePending[0])
                return;
            restorePending[0] = true;
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                if (!compact && !closed.get() && wide.getMapped()
                        && wide.getProperty("min-position") instanceof Integer min
                        && wide.getProperty("max-position") instanceof Integer max && min <= max) {
                    dividerBounds[0] = min;
                    dividerBounds[1] = max;
                    int position = Math.clamp(dividerPosition[0], min, max);
                    if (wide.getPosition() != position)
                        wide.setPosition(position);
                }
                restorePending[0] = false;
                return false;
            });
        };
        wide.onNotify("position", _ -> {
            if (compact || closed.get() || !wide.getMapped() || restorePending[0])
                return;
            if (Objects.equals(wide.getProperty("min-position"), dividerBounds[0])
                    && Objects.equals(wide.getProperty("max-position"), dividerBounds[1]))
                dividerPosition[0] = wide.getPosition();
            else
                restoreDivider.run();
        });
        wide.onNotify("min-position", _ -> restoreDivider.run());
        wide.onNotify("max-position", _ -> restoreDivider.run());
        wide.onMap(restoreDivider::run);
        var narrow = new Breakpoint(BreakpointCondition.parse("max-width: 720sp"));
        narrow.onApply(() -> {
            compact = true;
            window.addCssClass("sencentra-compact");
            wide.setStartChild(null);
            wide.setEndChild(null);
            listPage.setChild(sidebar.widget());
            chatPage.setChild(chat);
            compactNavigation.setShowContent(selected != null && !globalSearch.isOpen());
            toolbar.setContent(compactNavigation);
            backToChats.setVisible(compactNavigation.getShowContent());
        });
        narrow.onUnapply(() -> {
            compact = false;
            backToChats.setVisible(false);
            window.removeCssClass("sencentra-compact");
            listPage.setChild(null);
            chatPage.setChild(null);
            wide.setStartChild(sidebar.widget());
            wide.setEndChild(chat);
            wide.setPosition(dividerPosition[0]);
            toolbar.setContent(wide);
            restoreDivider.run();
        });
        boolean macOS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
        window.setSizeRequest(macOS ? 360 : 320, 300);
        window.addBreakpoint(narrow);
    }

    private boolean navigateBack() {
        if (closed.get() || actionPending || attachments.busy() || confirmationOpen || panels.isOpen()
                || window.getVisibleDialog() != null || historyView.menuOpen())
            return false;
        if (localSearch.isOpen() && "search".equals(chatHeaders.getVisibleChildName())) {
            closeLocalSearch();
            return true;
        }
        if (globalSearch.isOpen()) {
            closeGlobalSearch();
            return true;
        }
        if (compact && compactNavigation.getShowContent()) {
            compactNavigation.setShowContent(false);
            return true;
        }
        if (sidebar.canReturnFromArchive()) {
            switchMode(Mode.CHATS);
            return true;
        }
        return false;
    }

    private void openGlobalSearch() {
        if (closed.get() || actionPending || attachments.busy() || confirmationOpen || panels.isOpen())
            return;
        if (localSearch.isOpen())
            closeLocalSearch();
        if (compact) {
            compactNavigation.setShowContent(false);
            if (selected != null)
                return;
        }
        sidebar.showSearch(true);
        globalSearch.open();
    }

    private void closeGlobalSearch() {
        globalSearch.close();
        sidebar.showSearch(false);
    }

    private void openLocalSearch() {
        if (closed.get() || selected == null || actionPending || attachments.busy() || confirmationOpen
                || panels.isOpen())
            return;
        if (globalSearch.isOpen())
            closeGlobalSearch();
        stopTyping();
        historyView.dismissMenu();
        localSearch.open(selected);
        syncLocalSearchView();
        localSearch.focus();
    }

    private void closeLocalSearch() {
        boolean restoreFocus = localSearch.isOpen() || "search".equals(chatHeaders.getVisibleChildName())
                || "search".equals(chatPages.getVisibleChildName());
        localSearch.close();
        syncLocalSearchView();
        if (restoreFocus)
            restoreComposerFocus();
    }

    private void syncLocalSearchView() {
        if (selected == null && localSearch.isOpen())
            localSearch.close();
        boolean searching = selected != null && localSearch.isOpen();
        String page = searching ? "search" : "chat";
        if (!page.equals(chatHeaders.getVisibleChildName()))
            chatHeaders.setVisibleChildName(page);
        GtkMotion.slide(chatPages, page, searching);
        UiUpdates.visible(chatHeaders, selected != null);
    }

    private void switchMode(Mode nextMode) {
        if (actionPending || attachments.busy() || confirmationOpen)
            return;
        boolean changed = mode != nextMode;
        mode = nextMode;
        if (changed)
            resetSidebarWindow();
        sidebar.mode(mode.name(), changed);
        if (changed) {
            chatRoute.visiblePeers(List.of());
            sidebar.select(selected);
        }
        refresh(lastSidebar == null ? ALL : SIDEBAR);
    }

    private void resetSidebarWindow() {
        sidebarLimit = PAGE_SIZE;
        sidebarGeneration++;
        sidebarPrefetchFailed = false;
    }

    private void prefetchSidebar() {
        if (closed.get() || refreshCoordinator.loading() || sidebarPrefetchFailed || lastSidebar == null
                || !lastSidebar.more() || !request().sidebar().equals(lastSidebarRequest) || globalSearch.isOpen()
                || !sidebar.nearBottom() || sidebarLimit > Integer.MAX_VALUE - PAGE_SIZE - 1)
            return;
        sidebarLimit += PAGE_SIZE;
        refresh(SIDEBAR);
    }

    private void openAddContact() {
        if (closed.get() || actionPending || attachments.busy() || confirmationOpen || panels.isOpen()
                || window.getVisibleDialog() != null)
            return;
        panels.addContact(entry -> {
            if (closed.get())
                return;
            if (globalSearch.isOpen())
                closeGlobalSearch();
            search.setText("");
            switchMode(Mode.CONTACTS);
            select(new Row(entry.nodeId(), entry.label(), tr("Contact")));
        }, this::restoreComposerFocus);
    }

    private void closeConversation() {
        var previousDrafts = drafts.previews();
        if (!saveDraft()) {
            compactNavigation.setShowContent(true);
            return;
        }
        selected = selectedLabel = null;
        selectionGeneration++;
        closeLocalSearch();
        stopTyping();
        activity.clearFocus();
        window.setFocus(null);
        sidebar.select(null);
        chatRoute.select(null);
        toasts.dismiss();
        replyId = editId = originalDraft = null;
        description = "";
        setComposer("");
        showActionError("");
        highlightedMessage = historyAnchor = historyFallback = null;
        historyNewerCount = 0;
        historyPrefetchFailed = false;
        lastHistory = null;
        lastHistoryRequest = null;
        historyView.reset();
        historyView.renderOperations(null, List.of(), List.of());
        historyView.render(null, List.of(), Map.of(), null, false, false);
        showLoadedChat();
        if (!previousDrafts.equals(drafts.previews()))
            refresh(SIDEBAR);
    }

    private void select(Row row) {
        if (actionPending || attachments.busy() || confirmationOpen)
            return;
        closeLocalSearch();
        if (Objects.equals(selected, row.peerId())) {
            showConversation();
            return;
        }
        var previousDrafts = drafts.previews();
        if (!saveDraft())
            return;
        stopTyping();
        toasts.dismiss();
        Draft draft = drafts.restore(row.peerId());
        replyId = draft == null ? null : draft.reply();
        editId = draft == null ? null : draft.edit();
        originalDraft = draft == null ? null : draft.original();
        description = draft == null ? "" : draft.description();
        setComposer(draft == null ? "" : draft.text());
        highlightedMessage = null;
        selected = row.peerId();
        selectionGeneration++;
        chatRoute.select(selected);
        sidebar.select(selected);
        UiUpdates.text(peerProfileStatus, "");
        UiUpdates.visible(peerProfileStatus, false);
        activity.select(selected, window.isActive() && !panels.isOpen());
        lastInput = 0;
        showActionError("");
        updateComposer();
        selectedLabel = row.label();
        historyAnchor = historyFallback = null;
        historyNewerCount = 0;
        historyPrefetchFailed = false;
        chatHeader.select(selectedLabel, row.avatar());
        UiUpdates.visible(typing, false);
        activity.requestTypingWork();
        historyView.reset();
        historyView.beginLoading();
        historyView.renderOperations(selected, List.of(), List.of());
        if (compact)
            compactNavigation.setShowContent(true);
        refresh(HISTORY | PROFILE | OPERATIONS | (previousDrafts.equals(drafts.previews()) ? 0 : SIDEBAR));
    }

    private void showConversation() {
        if (compact)
            compactNavigation.setShowContent(true);
        restoreComposerFocus();
    }

    private void showLoadedChat() {
        if (historyView.finishLoading() && !globalSearch.isOpen())
            restoreComposerFocus();
    }

    private void jumpTo(GtkPanels.Jump target) {
        if (closed.get() || actionPending || attachments.busy() || confirmationOpen)
            return;
        select(new Row(target.peer(), target.label(), ""));
        if (!Objects.equals(selected, target.peer()))
            return;
        highlightedMessage = target.messageId();
        historyAnchor = target.messageId();
        historyFallback = null;
        historyNewerCount = HISTORY_STEP;
        historyView.jumpOnNextRender(target.messageId());
        historyPrefetchFailed = false;
        refresh(HISTORY);
    }

    private void latestHistory(String peer) {
        historyAnchor = historyFallback = null;
        historyNewerCount = 0;
        highlightedMessage = null;
        historyPrefetchFailed = false;
        historyView.followNextRender(peer);
    }

    private void invalidate(int areas) {
        refreshCoordinator.invalidate(areas);
    }

    private Request request() {
        return new Request(
                new SidebarRequest(mode, mode == Mode.CONTACTS ? search.getText() : "", sidebarLimit, sidebarGeneration,
                        mode == Mode.CONTACTS ? Map.of() : drafts.previews()),
                new HistoryRequest(selected, selectionGeneration, historyAnchor, historyFallback, historyNewerCount,
                        highlightedMessage));
    }

    private void refresh() {
        refresh(ALL);
    }

    private void refresh(int areas) {
        refreshCoordinator.refresh(areas);
    }

    private void pinReadingWindow() {
        HistoryRequest current = request().history();
        if (historyAnchor != null || !currentHistory(current) || lastHistory.newer()
                || !current.equals(lastHistoryRequest) || lastHistory.messages().size() < HISTORY_WINDOW
                || !historyView.ready(selected) || historyView.scrollPending() || historyView.followingLatest(selected)
                || historyView.nearBottom())
            return;
        List<ConversationMessage> items = lastHistory.messages();
        historyAnchor = items.getLast().messageId();
        historyFallback = items.get(items.size() - 2).messageId();
        historyNewerCount = 0;
    }

    private boolean currentHistory(HistoryRequest requested) {
        return lastHistory != null && lastHistoryRequest != null
                && lastHistoryRequest.generation() == requested.generation()
                && Objects.equals(lastHistoryRequest.peerId(), requested.peerId());
    }

    private void completeRefresh(Request requested, Request current, Snapshot result, int accepted) {
        int failed = result.failed() & accepted;
        int ready = accepted & ~failed;
        failedAreas = (failedAreas & ~accepted) | failed;
        if ((failed & SIDEBAR) != 0) {
            sidebarPrefetchFailed = true;
            if (lastSidebarRequest != null && requested.sidebar().generation() == lastSidebarRequest.generation())
                sidebarLimit = lastSidebarRequest.limit();
        }
        if ((failed & HISTORY) != 0) {
            historyPrefetchFailed = true;
            if (currentHistory(current.history())) {
                historyAnchor = lastHistoryRequest.anchor();
                historyFallback = lastHistoryRequest.fallback();
                historyNewerCount = lastHistoryRequest.newerCount();
                highlightedMessage = lastHistoryRequest.target();
            }
            showLoadedChat();
        }
        UiUpdates.text(status, failedAreas == 0 ? "" : tr("Could not load local data."));
        UiUpdates.visible(status, failedAreas != 0);
        if (ready != 0)
            render(requested, result, ready);
    }

    private void render(Request request, Snapshot snapshot, int areas) {
        if ((areas & NETWORK) != 0)
            sidebar.connection(snapshot.network().connected(), snapshot.network().port());
        if ((areas & PROFILE) != 0) {
            ProfileSnapshot profile = snapshot.profile();
            sidebar.profile(profile.name(), profile.selfAvatar());
            if (selected != null && profile.peerLabel() != null) {
                selectedLabel = profile.peerLabel();
                chatHeader.update(selectedLabel, profile.peerAvatar(), profile.peerStatus());
            }
        }
        if ((areas & SIDEBAR) != 0)
            renderSidebar(request.sidebar(), snapshot.sidebar());
        boolean operationsChanged = (areas & OPERATIONS) != 0 && !lastOperations.equals(snapshot.operations());
        if ((areas & OPERATIONS) != 0)
            lastOperations = snapshot.operations();
        if ((areas & HISTORY) != 0) {
            HistoryWindow history = snapshot.history();
            if (!currentHistory(request.history()) || !lastHistory.messages().equals(history.messages())
                    || operationsChanged)
                historyView.renderOperations(selected, history.messages(), lastOperations);
            boolean preserve = currentHistory(request.history()) && (lastHistory.newer() || history.newer());
            boolean animateRemovals = currentHistory(request.history()) && request.history().newerCount() == 0;
            historyView.render(selected, history.messages(), history.references(), highlightedMessage, preserve,
                    animateRemovals);
            if (highlightedMessage != null
                    && history.messages().stream().noneMatch(item -> highlightedMessage.equals(item.messageId()))) {
                highlightedMessage = null;
                if (!history.anchorFound())
                    showActionError(tr("Original message unavailable."));
            }
            List<ConversationMessage> items = history.messages();
            historyAnchor = history.newer() && !items.isEmpty() ? items.getLast().messageId() : null;
            historyFallback = historyAnchor != null && items.size() > 1 ? items.get(items.size() - 2).messageId()
                    : null;
            historyNewerCount = 0;
            historyPrefetchFailed = false;
            lastHistory = history;
            lastHistoryRequest = request().history();
        } else if (operationsChanged) {
            List<ConversationMessage> messages = currentHistory(request().history()) ? lastHistory.messages()
                    : List.of();
            historyView.renderOperations(selected, messages, lastOperations);
        }
        if ((areas & (SIDEBAR | PROFILE)) != 0)
            prioritizeProfiles();
        if ((areas & (SIDEBAR | HISTORY)) != 0)
            updateComposer();
        if ((areas & HISTORY) != 0)
            showLoadedChat();
    }

    private void renderSidebar(SidebarRequest request, SidebarSnapshot snapshot) {
        sidebar.archiveUnread(snapshot.archiveUnread());
        boolean reset = lastSidebarRequest == null || lastSidebarRequest.generation() != request.generation();
        sidebarPrefetchFailed = false;
        if (lastSidebar == null || !request.equals(lastSidebarRequest) || !lastSidebar.rows().equals(snapshot.rows()))
            sidebar.render(snapshot.rows(), request.mode().name(), selected, reset, row -> {
                if (actionPending || attachments.busy() || confirmationOpen || mode != request.mode()
                        || sidebarGeneration != request.generation())
                    return;
                select(row);
            });
        chatRoute.visiblePeers(snapshot.rows().stream().map(row -> Objects.requireNonNull(row).peerId()).toList());
        lastSidebar = snapshot;
        lastSidebarRequest = request;
    }

    private void prioritizeProfiles() {
        var peers = new ArrayList<String>();
        if (selected != null)
            peers.add(selected);
        if (lastSidebar != null)
            for (Row row : lastSidebar.rows())
                peers.add(row.peerId());
        runtime.prioritizePeerProfiles(peers);
    }

    private void fileAction(Supplier<? extends FileOperations.Operation<?>> operation, String message) {
        perform(() -> Objects.requireNonNull(operation.get()).completion(), message, () -> {
        }, true);
    }

    private void confirmFile(String prompt, Supplier<? extends FileOperations.Operation<?>> operation, String message) {
        confirmAction(prompt, tr("Confirm"), () -> fileAction(operation, message));
    }

    private void confirmAction(String prompt, String accept, Runnable action) {
        if (closed.get() || selected == null || actionPending || attachments.busy() || confirmationOpen)
            return;
        String peer = selected;
        confirmationOpen = true;
        updateComposer();
        try {
            GtkWidgets.confirm(window, prompt, accept, () -> {
                confirmationOpen = false;
                updateComposer();
                if (!closed.get() && Objects.equals(selected, peer) && !actionPending) {
                    cancelAction();
                    action.run();
                }
            }, () -> {
                confirmationOpen = false;
                updateComposer();
                restoreComposerFocus();
            });
        } catch (RuntimeException error) {
            confirmationOpen = false;
            updateComposer();
            showActionError(tr("Could not display confirmation."));
        }
    }

    private boolean canAttach() {
        return !closed.get() && selected != null && !actionPending && !attachments.busy() && editId == null
                && !confirmationOpen && !panels.isOpen() && !localSearch.isOpen();
    }

    private void queueAttachment(String peer, Supplier<? extends CompletionStage<?>> enqueue) {
        stopTyping();
        actionPending = true;
        updateComposer();
        showActionError("");
        try {
            var stage = enqueue.get();
            if (stage == null)
                throw new IllegalStateException("File offer did not return a completion stage");
            stage.whenComplete((value, error) -> finishAction(error == null, tr("File offer queued."), () -> {
                drafts.remove(peer);
                setComposer("");
                replyId = editId = originalDraft = null;
                description = "";
                latestHistory(peer);
            }, true));
        } catch (RuntimeException error) {
            finishAction(false, tr("File offer queued."), () -> {
            }, true);
        }
    }

    private String composeText() {
        return GtkWidgets.text(composer);
    }

    private void setComposer(String text) {
        programmaticChange = true;
        try {
            composer.getBuffer().setText(text, -1);
        } finally {
            programmaticChange = false;
        }
    }

    private boolean saveDraft() {
        if (selected == null)
            return true;
        if (drafts.save(selected, new Draft(composeText(), replyId, editId, originalDraft, description)))
            return true;
        showActionError(tr("Too many open drafts. Send or clear this draft before switching."));
        return false;
    }

    private void updateComposer() {
        syncLocalSearchView();
        boolean available = (!actionPending || textSubmissionPending) && !attachments.busy() && !confirmationOpen;
        boolean enabled = selected != null && available;
        var page = compactNavigation.getContent();
        if (page != null)
            page.setCanPop(!actionPending && !attachments.busy() && !confirmationOpen);
        UiUpdates.sensitive(peerDetails, enabled);
        UiUpdates.sensitive(searchChat, enabled);
        sidebar.setActionsEnabled(available, mode.name());
        chatComposer.update(selected != null, enabled, actionPending, editId != null, replyId != null, description,
                composeText());

    }

    private void focusComposer() {
        if (!closed.get() && selected != null && !actionPending && !attachments.busy() && !confirmationOpen
                && !panels.isOpen() && !localSearch.isOpen() && !historyView.menuOpen()
                && window.getVisibleDialog() == null && (!compact || compactNavigation.getShowContent())
                && composer.getMapped() && !historyView.loading()) {
            composer.grabFocus();
        }
    }

    private void restoreComposerFocus() {
        var focus = window.getFocus();
        if (touchInput || globalSearch.isOpen() || localSearch.isOpen()
                || focus != null && (focus.equals(search) || focus.isAncestor(search)))
            return;
        focusComposer();
    }

    private boolean current(ConversationMessage message) {
        return !actionPending && Objects.equals(selected, message.peerId());
    }

    private void chooseReply(ConversationMessage message) {
        if (!current(message))
            return;
        cancelAction();
        replyId = message.messageId();
        description = "Reply: " + preview(message);
        updateComposer();
        composer.grabFocus();
    }

    private boolean canEditLatest() {
        return !closed.get() && selected != null && !actionPending && !attachments.busy() && !confirmationOpen
                && replyId == null && editId == null && !panels.isOpen() && !globalSearch.isOpen()
                && !localSearch.isOpen() && window.getVisibleDialog() == null
                && !historyView.loading() && composer.hasFocus() && composeText().isEmpty();
    }

    private boolean editLatest() {
        if (!canEditLatest())
            return false;
        if (latestEditPending)
            return true;
        latestEditPending = true;
        String peer = selected;
        long generation = selectionGeneration, revision = composerRevision;
        try {
            queries.execute(() -> {
                ConversationMessage message = null;
                boolean failed = false;
                try {
                    message = runtime.getChatService().latestEditableMessage(peer).orElse(null);
                } catch (Exception failure) {
                    failed = true;
                }
                ConversationMessage result = message;
                boolean error = failed;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    latestEditPending = false;
                    if (generation != selectionGeneration || revision != composerRevision || !canEditLatest())
                        return false;
                    if (error)
                        showActionError(tr("Could not load the last sent message."));
                    else if (result != null)
                        chooseEdit(result);
                    return false;
                });
            });
        } catch (RejectedExecutionException failure) {
            latestEditPending = false;
        }
        return true;
    }

    private void chooseEdit(ConversationMessage message) {
        if (!current(message) || !message.outgoing())
            return;
        cancelAction();
        originalDraft = composeText();
        editId = message.messageId();
        description = "Editing: " + preview(message);
        setComposer(message.text() == null ? "" : message.text());
        try (var arena = Arena.ofConfined()) {
            var end = new TextIter(arena);
            composer.getBuffer().getEndIter(end);
            composer.getBuffer().placeCursor(end);
        }
        updateComposer();
        composer.grabFocus();
    }

    private void cancelAction() {
        if (actionPending)
            return;
        composerRevision++;
        if (editId != null)
            setComposer(originalDraft == null ? "" : originalDraft);
        replyId = editId = originalDraft = null;
        description = "";
        updateComposer();
    }

    private void chooseDelete(ConversationMessage message) {
        if (closed.get() || !current(message) || attachments.busy() || confirmationOpen || panels.isOpen())
            return;
        confirmationOpen = true;
        updateComposer();
        Runnable dismissed = () -> {
            confirmationOpen = false;
            updateComposer();
            restoreComposerFocus();
        };
        try {
            DeleteDialog.show(window, message.outgoing(),
                    message.attachment() != null && message.attachment().canCancel(), everyone -> {
                        confirmationOpen = false;
                        updateComposer();
                        if (!closed.get() && current(message))
                            perform(() -> runtime.getChatService().deleteMessage(message.peerId(), message.messageId(),
                                    everyone), tr("Deletion requested."), () -> {
                                        if (message.messageId().equals(replyId) || message.messageId().equals(editId))
                                            cancelAction();
                                    }, true);
                    }, dismissed);
        } catch (RuntimeException error) {
            dismissed.run();
            showActionError(tr("Could not display confirmation."));
        }
    }

    private void showActionError(String message) {
        UiUpdates.text(actionStatus, message);
        UiUpdates.visible(actionStatus, !message.isBlank());
    }

    private void submit() {
        if (selected == null || actionPending || attachments.busy() || confirmationOpen)
            return;
        String text = composeText();
        if (text.isBlank())
            return;
        if (text.length() > 262144) {
            showActionError(tr("Message is too long."));
            focusComposer();
            return;
        }
        String peer = selected, reply = replyId, edit = editId;
        stopTyping();
        perform(() -> edit == null ? runtime.getChatService().sendMessage(peer, text, reply, true)
                : runtime.getChatService().editMessage(peer, edit, text), edit == null ? null : tr("Edit queued."), () -> {
                    setComposer(edit == null ? "" : originalDraft == null ? "" : originalDraft);
                    replyId = editId = originalDraft = null;
                    description = "";
                    if (edit == null) {
                        drafts.remove(peer);
                        latestHistory(peer);
                    }
                    lastInput = 0;
                }, true, true);
    }

    private void perform(Supplier<? extends CompletionStage<?>> action, String success, Runnable after) {
        perform(action, success, after, false);
    }

    private void perform(Supplier<? extends CompletionStage<?>> action, String success, Runnable after,
            boolean restoreFocus) {
        perform(action, success, after, restoreFocus, false);
    }

    private void perform(Supplier<? extends CompletionStage<?>> action, String success, Runnable after,
            boolean restoreFocus, boolean textSubmission) {
        if (actionPending || attachments.busy() || closed.get())
            return;
        actionPending = true;
        textSubmissionPending = textSubmission;
        updateComposer();
        showActionError("");
        try {
            commands.execute(() -> {
                try {
                    Objects.requireNonNull(action.get())
                            .whenComplete((value, error) -> finishAction(error == null && !Boolean.FALSE.equals(value),
                                    success, after, restoreFocus));
                } catch (Exception exception) {
                    finishAction(false, success, after, restoreFocus);
                }
            });
        } catch (RejectedExecutionException failure) {
            finishAction(false, success, after, restoreFocus);
        }
    }

    private void finishAction(boolean success, String message, Runnable after, boolean restoreFocus) {
        if (closed.get())
            return;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            if (closed.get())
                return false;
            actionPending = false;
            textSubmissionPending = false;
            if (success) {
                after.run();
                toasts.show(message);
            }
            showActionError(success ? "" : tr("Operation failed. Check message state and settings; retry if appropriate."));
            updateComposer();
            refresh(SIDEBAR | HISTORY | OPERATIONS);
            if (restoreFocus)
                restoreComposerFocus();
            return false;
        });
    }

    private void updateConversationActivity() {
        boolean active = !closed.get() && window.isActive() && !panels.isOpen() && !attachments.busy()
                && !confirmationOpen && selected != null && !localSearch.isOpen() && window.getVisibleDialog() == null
                && !historyView.loading();
        boolean currentHistory = active && currentHistory(request().history()) && historyView.ready(selected)
                && !historyView.scrollPending();
        activity.tick(selected, active, currentHistory, historyView.widget(), historyView.content(),
                currentHistory ? lastHistory.messages() : List.of(), historyView.messages());
        historyView.updateLatest(selected != null, currentHistory(request().history()) && lastHistory.newer());
        if (selected != null && historyView.ready(selected) && !localSearch.isOpen())
            historyView.updatePhotos();
        if (currentHistory && !refreshCoordinator.loading() && !historyPrefetchFailed && !actionPending
                && !confirmationOpen && lastHistoryRequest.equals(request().history()) && !historyView.menuOpen()
                && !lastHistory.messages().isEmpty()) {
            List<ConversationMessage> items = lastHistory.messages();
            if (lastHistory.older() && historyView.nearTop()) {
                historyAnchor = items.getFirst().messageId();
                historyFallback = items.size() > 1 ? items.get(1).messageId() : null;
                historyNewerCount = HISTORY_STEP;
            } else if (lastHistory.newer() && historyView.nearBottom()) {
                historyAnchor = items.getLast().messageId();
                historyFallback = items.size() > 1 ? items.get(items.size() - 2).messageId() : null;
                historyNewerCount = HISTORY_STEP;
            } else
                return;
            highlightedMessage = null;
            refresh(HISTORY);
        }
    }

    private void updateTyping() {
        String peer = selected;
        boolean active = peer != null && window.isActive() && !actionPending && !attachments.busy() && !confirmationOpen
                && !panels.isOpen() && !localSearch.isOpen() && window.getVisibleDialog() == null && editId == null
                && lastInput != 0 && System.nanoTime() - lastInput < 3_000_000_000L && !composeText().isBlank();
        activity.updateTyping(active ? peer : null);
    }

    private void stopTyping() {
        lastInput = 0;
        activity.updateTyping(null);
    }
}
