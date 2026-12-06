package io.github.q7nm.sencentra.gui.chat;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.RevealerTransitionType;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Stack;
import org.gnome.gtk.Widget;
import org.gnome.gtk.Window;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.gui.widgets.GtkMotion;
import io.github.q7nm.sencentra.gui.widgets.GtkWidgets;
import io.github.q7nm.sencentra.gui.widgets.PeerAvatarCache;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;
import io.github.q7nm.sencentra.messaging.model.HistorySearchPage;

final class GlobalSearchPage {

    private static final int BATCH = 30;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd MMM HH:mm")
            .withZone(ZoneId.systemDefault());

    private enum Scope {

        MESSAGES, CHATS
    }

    private record Request(long generation, String query, Scope scope, HistorySearchPage.Cursor cursor, int offset,
            String peer) {
    }

    private record Key(String peer, String messageId) {
    }

    private record Result(String peer, String label, String detail, String date, String messageId, byte[] avatar) {

        Key key() {
            return new Key(peer, messageId);
        }
    }

    private record Batch(List<Result> results, HistorySearchPage.Cursor next, boolean more, int offset) {
    }

    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final AtomicBoolean closed;
    private final Consumer<GtkPanels.Jump> jump;
    private final Consumer<ChatSidebar.Row> select;
    private final BooleanSupplier canSelect;
    private final boolean conversationOnly;
    private String peer;
    private final PeerAvatarCache avatars = new PeerAvatarCache(80);
    private final Box header = new Box(Orientation.HORIZONTAL, 6), root = new Box(Orientation.VERTICAL, 8);
    private final Stack pages = new Stack();
    private final Map<Scope, ResultPane> panes = new LinkedHashMap<>();

    private static final class ResultPane {

        final Box root = new Box(Orientation.VERTICAL, 8), rows = new Box(Orientation.VERTICAL, 0);
        final Map<Key, ResultRow> views = new LinkedHashMap<>();
        final Label status = new Label("Search messages or chats");
        final ScrolledWindow scroll = new ScrolledWindow();
    }

    private final Entry query = FormFields.input("", "Search", 256);
    private final Button messages = Button.withLabel("Messages"), chats = Button.withLabel("Chats");
    private final Map<Key, Result> results = new LinkedHashMap<>();
    private boolean replacing;
    private boolean open, loading, more, ready, jumping, prefetchQueued;
    private long generation;
    private int offset;
    private HistorySearchPage.Cursor cursor;
    private Scope scope = Scope.MESSAGES;

    GlobalSearchPage(Window window, NodeRuntime runtime, ExecutorService worker, AtomicBoolean closed, Runnable back,
            Consumer<GtkPanels.Jump> jump, Consumer<ChatSidebar.Row> select, BooleanSupplier canSelect) {
        this(window, runtime, worker, closed, back, jump, select, canSelect, false);
    }

    GlobalSearchPage(Window window, NodeRuntime runtime, ExecutorService worker, AtomicBoolean closed, Runnable back,
            Consumer<GtkPanels.Jump> jump, Consumer<ChatSidebar.Row> select, BooleanSupplier canSelect,
            boolean conversationOnly) {
        this.conversationOnly = conversationOnly;
        this.runtime = runtime;
        this.worker = worker;
        this.closed = closed;
        this.jump = jump;
        this.select = select;
        this.canSelect = canSelect;
        FormFields.install(window);
        Button returnButton = new Button();
        returnButton.setChild(SencentraIcons.create(SencentraIcons.Kind.LEFT));
        returnButton.addCssClass("sencentra-sidebar-action");
        returnButton.addCssClass("flat");
        returnButton.setTooltipText("Close search");
        returnButton.onClicked(back::run);
        header.append(returnButton);
        header.append(query);
        if (conversationOnly) {
            header.addCssClass("sencentra-chat-search-header");
            root.addCssClass("sencentra-chat-search");
            query.setPlaceholderText("Search in this chat");
        }
        Box tabs = new Box(Orientation.HORIZONTAL, 4);
        tabs.setHomogeneous(true);
        messages.addCssClass("sencentra-sidebar-mode");
        messages.addCssClass("flat");
        chats.addCssClass("sencentra-sidebar-mode");
        chats.addCssClass("flat");
        tabs.append(messages);
        tabs.append(chats);
        if (!conversationOnly)
            root.append(tabs);
        root.setMarginStart(8);
        root.setMarginEnd(8);
        root.setMarginBottom(8);
        root.setVexpand(true);
        pages.setVexpand(true);
        pages.setHexpand(true);
        for (Scope value : Scope.values()) {
            if (conversationOnly && value == Scope.CHATS)
                continue;
            ResultPane pane = new ResultPane();
            pane.status.setText(conversationOnly ? "Search messages and filenames in this chat"
                    : value == Scope.CHATS ? "Search chats by name" : "Search messages and filenames");
            panes.put(value, pane);
            GtkWidgets.configureVerticalScroll(pane.scroll);
            pane.scroll.setPropagateNaturalWidth(false);
            pane.scroll.setVexpand(true);
            pane.scroll.setChild(pane.rows);
            pane.root.append(pane.scroll);
            pane.rows.setMarginEnd(4);
            pane.status.setWrap(true);
            pane.status.setHalign(Align.CENTER);
            pane.status.addCssClass("dim-label");
            pane.root.append(pane.status);
            var adjustment = pane.scroll.getVadjustment();
            adjustment.onNotify("value", ignored -> {
                if (scope == value)
                    schedulePrefetch();
            });
            adjustment.onNotify("upper", ignored -> {
                if (scope == value)
                    schedulePrefetch();
            });
            adjustment.onNotify("page-size", ignored -> {
                if (scope == value)
                    schedulePrefetch();
            });
            pages.addNamed(pane.root, value.name());
        }
        pages.setVisibleChildName(scope.name());
        root.append(pages);
        messages.onClicked(() -> switchScope(Scope.MESSAGES));
        chats.onClicked(() -> switchScope(Scope.CHATS));
        query.onChanged(this::restart);
        query.onActivate(() -> {
            if (open && !ready && !query.getText().isBlank()) {
                ready = true;
                more = true;
                load();
            }
        });
        updateTabs();
    }

    Box header() {
        return header;
    }

    Box widget() {
        return root;
    }

    boolean isOpen() {
        return open;
    }

    void focus() {
        if (open)
            query.grabFocus();
    }

    void open() {
        open(null);
    }

    void open(String targetPeer) {
        if (conversationOnly && targetPeer == null)
            return;
        if (!open || !Objects.equals(peer, targetPeer)) {
            open = false;
            clearAll();
            peer = targetPeer;
            query.setText("");
            open = true;
            scope = Scope.MESSAGES;
            pages.setVisibleChildName(scope.name());
            updateTabs();
            restart();
        }
        query.grabFocus();
    }

    void close() {
        if (!open)
            return;
        open = false;
        long expected = ++generation;
        ready = false;
        more = false;
        jumping = false;
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, pages.getTransitionDuration() + 40, () -> {
            if (!open && generation == expected) {
                query.setText("");
                clearAll();
            }
            return false;
        });
    }

    private void switchScope(Scope value) {
        if (conversationOnly || scope == value)
            return;
        boolean forward = value.ordinal() > scope.ordinal();
        scope = value;
        updateTabs();
        restart();
        GtkMotion.slide(pages, value.name(), forward);
        query.grabFocus();
    }

    private void updateTabs() {
        UiUpdates.css(messages, "sencentra-selected", scope == Scope.MESSAGES);
        UiUpdates.css(chats, "sencentra-selected", scope == Scope.CHATS);
    }

    private ResultPane pane() {
        return Objects.requireNonNull(panes.get(scope));
    }

    private void clearAll() {
        results.clear();
        cursor = null;
        offset = 0;
        replacing = true;
        for (ResultPane pane : panes.values()) {
            GtkWidgets.clear(pane.rows);
            pane.views.clear();
            var adjustment = pane.scroll.getVadjustment();
            adjustment.setValue(adjustment.getLower());
        }
    }

    private void restart() {
        if (!open)
            return;
        long expected = ++generation;
        ready = false;
        more = false;
        jumping = false;
        results.clear();
        cursor = null;
        offset = 0;
        replacing = true;
        String text = query.getText().strip();
        if (text.isEmpty()) {
            renderResults();
            showStatus(conversationOnly ? "Search messages and filenames in this chat"
                    : scope == Scope.CHATS ? "Search chats by name" : "Search messages and filenames");
            return;
        }
        showStatus(pane().views.isEmpty() ? "Searching…" : "");
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 250, () -> {
            if (open && expected == generation && !ready) {
                ready = true;
                more = true;
                load();
            }
            return false;
        });
    }

    private void showStatus(String text) {
        Label status = pane().status;
        UiUpdates.text(status, text);
        UiUpdates.visible(status, !text.isBlank());
    }

    private void schedulePrefetch() {
        if (!open || prefetchQueued)
            return;
        prefetchQueued = true;
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 60, () -> {
            prefetchQueued = false;
            if (open && ready && more && !loading) {
                var adj = pane().scroll.getVadjustment();
                if (results.isEmpty() || adj.getUpper() - adj.getPageSize() - adj.getValue() < 160)
                    load();
            }
            return false;
        });
    }

    private void load() {
        if (closed.get() || !open || loading || !ready || !more || query.getText().isBlank())
            return;
        loading = true;
        Request request = new Request(generation, query.getText().strip(), scope, cursor, offset, peer);
        try {
            if (request.scope() == Scope.MESSAGES) {
                runtime.getChatService().searchHistory(request.peer(), request.query(), BATCH, request.cursor())
                        .whenComplete((page, error) -> {
                            if (error != null) {
                                finishAsync(request, null);
                                return;
                            }
                            if (page == null) {
                                finishAsync(request, null);
                                return;
                            }
                            execute(request, () -> messageBatch(page));
                        });
            } else
                execute(request, () -> chatBatch(request));
        } catch (RuntimeException error) {
            finishAsync(request, null);
        }
    }

    private interface LoadBatch {

        Batch get() throws Exception;
    }

    private void execute(Request request, LoadBatch loader) {
        if (closed.get())
            return;
        try {
            worker.execute(() -> {
                try {
                    finishAsync(request, loader.get());
                } catch (Exception error) {
                    finishAsync(request, null);
                }
            });
        } catch (RuntimeException error) {
            finishAsync(request, null);
        }
    }

    private Batch messageBatch(HistorySearchPage page) throws Exception {
        var result = new ArrayList<Result>();
        for (var hit : page.hits()) {
            String name = runtime.getPeerLabel(hit.peerId());
            String preview = (hit.outgoing() ? "You: " : "") + (hit.fileName() == null ? "" : hit.fileName() + " · ")
                    + hit.preview();
            result.add(new Result(hit.peerId(), name, preview, DATE.format(Instant.ofEpochMilli(hit.createdAt())),
                    hit.messageId(), avatars.peer(runtime, hit.peerId(), name)));
        }
        return new Batch(List.copyOf(result), page.next(), page.next() != null, 0);
    }

    private Batch chatBatch(Request request) throws Exception {
        var found = runtime.getChatService().searchConversations(request.query(), BATCH + 1, request.offset());
        var result = new ArrayList<Result>();
        for (var entry : found.subList(0, Math.min(BATCH, found.size()))) {
            var latest = entry.lastMessage();
            String preview = latest == null ? "No messages yet"
                    : (latest.outgoing() ? "You: " : "") + MessageText.singleLine(
                            latest.attachment() == null ? latest.text() : "File: " + latest.attachment().fileName(),
                            120);
            if (entry.archived())
                preview = "Archived · " + preview;
            String date = latest == null ? "" : DATE.format(Instant.ofEpochMilli(latest.createdAt()));
            result.add(new Result(entry.peerId(), entry.label(), preview, date, null,
                    avatars.peer(runtime, entry.peerId(), entry.label())));
        }
        return new Batch(List.copyOf(result), null, found.size() > BATCH, request.offset() + result.size());
    }

    private void finishAsync(Request request, Batch batch) {
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            loading = false;
            if (closed.get() || !open)
                return false;
            if (request.generation() != generation) {
                load();
                return false;
            }
            if (batch == null) {
                more = false;
                if (replacing) {
                    renderResults();
                    replacing = false;
                }
                showStatus("Search unavailable. Change the query to retry.");
                return false;
            }
            cursor = batch.next();
            offset = batch.offset();
            more = batch.more();
            for (Result result : batch.results())
                results.putIfAbsent(result.key(), result);
            renderResults();
            replacing = false;
            showStatus(results.isEmpty() ? (more ? "Searching…" : "No results found") : "");
            schedulePrefetch();
            return false;
        });
    }

    private void renderResults() {
        ResultPane pane = pane();
        for (Key key : List.copyOf(pane.views.keySet())) {
            if (!results.containsKey(key))
                retire(pane, key, pane.views.get(key));
        }
        Widget previous = null;
        for (Result result : results.values()) {
            Key key = result.key();
            ResultRow row = pane.views.get(key);
            if (row == null) {
                row = new ResultRow();
                pane.views.put(key, row);
                ResultRow created = row;
                row.wrapper.onNotify("child-revealed", ignored -> scheduleRetirement(pane, key, created));
                row.wrapper.onUnmap(() -> scheduleRetirement(pane, key, created));
                pane.rows.insertChildAfter(row.wrapper, previous);
            }
            row.retiring = false;
            UiUpdates.sensitive(row.button, true);
            row.update(result, generation, scope);
            if (!Objects.equals(row.wrapper.getPrevSibling(), previous))
                pane.rows.reorderChildAfter(row.wrapper, previous);
            previous = row.wrapper;
            UiUpdates.reveal(row.wrapper, true);
        }
    }

    private void retire(ResultPane pane, Key key, ResultRow row) {
        if (row.retiring)
            return;
        if (!pane.rows.getMapped()) {
            pane.rows.remove(row.wrapper);
            pane.views.remove(key);
            return;
        }
        row.retiring = true;
        UiUpdates.sensitive(row.button, false);
        UiUpdates.reveal(row.wrapper, false);
        scheduleRetirement(pane, key, row);
    }

    private void scheduleRetirement(ResultPane pane, Key key, ResultRow row) {
        if (!row.retiring || row.retirementQueued)
            return;
        row.retirementQueued = true;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            row.retirementQueued = false;
            if (row.retiring && pane.views.get(key) == row && !row.wrapper.getRevealChild()
                    && (!row.wrapper.getMapped() || !row.wrapper.getChildRevealed())) {
                pane.views.remove(key);
                if (Objects.equals(row.wrapper.getParent(), pane.rows))
                    pane.rows.remove(row.wrapper);
            }
            return false;
        });
    }

    private final class ResultRow {

        final Revealer wrapper = new Revealer();
        final Button button = new Button();
        final AvatarView avatar = new AvatarView(40);
        final Label name = compact(""), date = new Label(""), preview = compact("");
        Result result;
        Scope rowScope;
        long rowGeneration;
        boolean retiring, retirementQueued;

        ResultRow() {
            button.addCssClass("sencentra-sidebar-row");
            button.addCssClass("flat");
            button.setHexpand(true);
            Box line = new Box(Orientation.HORIZONTAL, 8);
            line.append(avatar.widget());
            Box details = new Box(Orientation.VERTICAL, 3);
            details.setHexpand(true);
            Box heading = new Box(Orientation.HORIZONTAL, 4);
            name.addCssClass("heading");
            name.setHexpand(true);
            heading.append(name);
            date.addCssClass("dim-label");
            date.addCssClass("caption");
            heading.append(date);
            details.append(heading);
            preview.addCssClass("dim-label");
            details.append(preview);
            line.append(details);
            button.setChild(line);
            button.onClicked(() -> {
                if (!retiring && rowGeneration == generation && rowScope == scope && result != null)
                    activate(result);
            });
            Box spacing = new Box(Orientation.VERTICAL, 0);
            spacing.setMarginBottom(4);
            spacing.append(button);
            wrapper.setChild(spacing);
            wrapper.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
        }

        void update(Result next, long current, Scope scope) {
            rowGeneration = current;
            rowScope = scope;
            if (result == next)
                return;
            result = next;
            UiUpdates.text(name, next.label());
            UiUpdates.text(date, next.date());
            UiUpdates.visible(date, !next.date().isBlank());
            UiUpdates.text(preview, next.detail().replaceAll("\\s+", " "));
            UiUpdates.tooltip(button, next.label() + "\n" + next.detail());
            avatar.setImage(next.avatar());
        }
    }

    private static Label compact(String text) {
        Label label = new Label(text);
        GtkWidgets.compactLabel(label);
        return label;
    }

    private void activate(Result result) {
        if (!open || jumping || !canSelect.getAsBoolean())
            return;
        if (result.messageId() == null) {
            select.accept(new ChatSidebar.Row(result.peer(), result.label(), result.detail(), 0, false, 0, false,
                    result.avatar()));
            return;
        }
        jumping = true;
        long expected = generation;
        try {
            worker.execute(() -> {
                GtkPanels.Jump target = null;
                try {
                    if (runtime.getChatService().hasHistoryMessage(result.peer(), result.messageId()))
                        target = new GtkPanels.Jump(result.peer(), result.label(), result.messageId());
                } catch (Exception ignored) {
                }
                GtkPanels.Jump resolved = target;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    if (!open || closed.get() || expected != generation)
                        return false;
                    jumping = false;
                    if (resolved == null)
                        showStatus("Message no longer available.");
                    else if (canSelect.getAsBoolean())
                        jump.accept(resolved);
                    return false;
                });
            });
        } catch (RuntimeException error) {
            jumping = false;
            showStatus("Could not open message.");
        }
    }
}
