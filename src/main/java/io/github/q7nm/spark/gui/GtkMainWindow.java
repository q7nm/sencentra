package io.github.q7nm.spark.gui;

import io.github.q7nm.spark.app.AppEvent;
import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.messaging.model.ConversationMessage;
import io.github.q7nm.spark.messaging.model.ConversationSummary;
import io.github.q7nm.spark.peer.DirectoryEntry;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.ApplicationWindow;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.ScrolledWindow;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

final class GtkMainWindow {
    private static final int PAGE_SIZE = 50;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd MMM HH:mm")
            .withZone(ZoneId.systemDefault());

    private enum Mode { CHATS, CONTACTS, ARCHIVE }

    private record Row(String peerId, String label, String detail) {}
    private record Request(Mode mode, String query, int offset, String peerId, int historyOffset) {}
    private record Snapshot(List<Row> rows, boolean more, List<ConversationMessage> history,
                            boolean older, int connected) {}

    private final ApplicationWindow window;
    private final GtkApplication.Session session;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean idleScheduled = new AtomicBoolean();
    private final Box rows = new Box(Orientation.VERTICAL, 4);
    private final Box messages = new Box(Orientation.VERTICAL, 8);
    private final Label header = new Label("Select a conversation");
    private final Label connection = new Label("");
    private final Label page = new Label("");
    private final Label status = new Label("");
    private final Entry search = new Entry();
    private final Button previous = Button.withLabel("Previous");
    private final Button next = Button.withLabel("Next");
    private final Button older = Button.withLabel("Older");
    private final Button newer = Button.withLabel("Newer");
    private final Button chats = Button.withLabel("Chats");
    private final Button contacts = Button.withLabel("Contacts");
    private final Button archive = Button.withLabel("Archive");
    private Mode mode = Mode.CHATS;
    private int offset;
    private int historyOffset;
    private String selected;
    private String selectedLabel;
    private boolean loading;
    private boolean dirty;
    private Runnable unsubscribe = () -> {};
    private Snapshot last;
    private Request lastRequest;

    GtkMainWindow(ApplicationWindow window, GtkApplication.Session session, ExecutorService worker) {
        this.window = window;
        this.session = session;
        this.runtime = session.runtime();
        this.worker = worker;
    }

    void show() {
        window.setDefaultSize(1080, 720);
        Box root = new Box(Orientation.HORIZONTAL, 12);
        root.setMarginTop(12);
        root.setMarginBottom(12);
        root.setMarginStart(12);
        root.setMarginEnd(12);

        Box sidebar = new Box(Orientation.VERTICAL, 8);
        sidebar.setSizeRequest(300, -1);
        Label brand = new Label("SPARK");
        brand.addCssClass("title-1");
        brand.setHalign(Align.START);
        sidebar.append(brand);
        sidebar.append(connection);
        Box modes = new Box(Orientation.HORIZONTAL, 4);
        modes.append(chats);
        modes.append(contacts);
        modes.append(archive);
        sidebar.append(modes);
        search.setPlaceholderText("Search contacts");
        search.setMaxLength(256);
        search.setVisible(false);
        sidebar.append(search);
        sidebar.append(scroll(rows));
        Box pagination = new Box(Orientation.HORIZONTAL, 4);
        pagination.append(previous);
        pagination.append(page);
        pagination.append(next);
        sidebar.append(pagination);
        String profile = session.profileName();
        Label self = new Label(profile == null || profile.isBlank() ? "Local profile" : profile);
        self.setWrap(true);
        self.setHalign(Align.START);
        sidebar.append(self);
        Label identity = new Label(session.nodeId());
        identity.setSelectable(true);
        identity.setWrap(true);
        identity.setMaxWidthChars(28);
        identity.setHalign(Align.START);
        sidebar.append(identity);
        Button quit = Button.withLabel("Quit SPARK");
        quit.onClicked(window::close);
        sidebar.append(quit);
        root.append(sidebar);

        Box chat = new Box(Orientation.VERTICAL, 8);
        chat.setHexpand(true);
        header.addCssClass("title-2");
        header.setWrap(true);
        header.setHalign(Align.START);
        chat.append(header);
        Box historyPages = new Box(Orientation.HORIZONTAL, 4);
        historyPages.append(older);
        historyPages.append(newer);
        chat.append(historyPages);
        chat.append(scroll(messages));
        status.setWrap(true);
        chat.append(status);
        Label composer = new Label("Message composition will be enabled in the next step.");
        composer.setWrap(true);
        composer.addCssClass("dim-label");
        chat.append(composer);
        root.append(chat);
        window.setChild(root);

        chats.onClicked(() -> switchMode(Mode.CHATS));
        contacts.onClicked(() -> switchMode(Mode.CONTACTS));
        archive.onClicked(() -> switchMode(Mode.ARCHIVE));
        search.onChanged(() -> { offset = 0; refresh(); });
        previous.onClicked(() -> { offset = Math.max(0, offset - PAGE_SIZE); refresh(); });
        next.onClicked(() -> { offset += PAGE_SIZE; refresh(); });
        older.onClicked(() -> { historyOffset += PAGE_SIZE; refresh(); });
        newer.onClicked(() -> { historyOffset = Math.max(0, historyOffset - PAGE_SIZE); refresh(); });
        window.onCloseRequest(() -> {
            closed.set(true);
            unsubscribe.run();
            return false;
        });
        unsubscribe = runtime.subscribe(event -> {
            if (event instanceof AppEvent.ConversationsChanged || event instanceof AppEvent.DirectoryChanged
                    || event instanceof AppEvent.NetworkChanged || event instanceof AppEvent.FileTransfersChanged) {
                invalidate();
            }
        });
        switchMode(Mode.CHATS);
    }

    private static ScrolledWindow scroll(Box child) {
        ScrolledWindow scrolled = new ScrolledWindow();
        scrolled.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
        scrolled.setHexpand(true);
        scrolled.setVexpand(true);
        scrolled.setChild(child);
        return scrolled;
    }

    private void switchMode(Mode nextMode) {
        mode = nextMode;
        offset = 0;
        search.setVisible(mode == Mode.CONTACTS);
        chats.setSensitive(mode != Mode.CHATS);
        contacts.setSensitive(mode != Mode.CONTACTS);
        archive.setSensitive(mode != Mode.ARCHIVE);
        refresh();
    }

    private void select(Row row) {
        if (Objects.equals(selected, row.peerId()) && historyOffset == 0) return;
        selected = row.peerId();
        selectedLabel = row.label();
        historyOffset = 0;
        header.setText(selectedLabel);
        clear(messages);
        refresh();
    }

    private void invalidate() {
        if (closed.get() || !idleScheduled.compareAndSet(false, true)) return;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            idleScheduled.set(false);
            if (!closed.get()) refresh();
            return false;
        });
    }

    private Request request() {
        return new Request(mode, mode == Mode.CONTACTS ? search.getText() : "", offset, selected, historyOffset);
    }

    private void refresh() {
        if (closed.get()) return;
        if (loading) {
            dirty = true;
            return;
        }
        loading = true;
        dirty = false;
        previous.setSensitive(false);
        next.setSensitive(false);
        older.setSensitive(false);
        newer.setSensitive(false);
        Request requested = request();
        worker.execute(() -> {
            Snapshot snapshot = null;
            boolean failed = false;
            try {
                snapshot = load(requested);
            } catch (Exception exception) {
                failed = true;
            }
            Snapshot result = snapshot;
            boolean failure = failed;
            if (closed.get()) return;
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                if (closed.get()) return false;
                loading = false;
                if (requested.equals(request())) {
                    if (failure) {
                        status.setText("Could not load local data.");
                        previous.setSensitive(offset > 0);
                        newer.setSensitive(selected != null && historyOffset > 0);
                    } else {
                        render(requested, result);
                    }
                } else {
                    dirty = true;
                }
                if (dirty) refresh();
                return false;
            });
        });
    }

    private Snapshot load(Request request) throws Exception {
        List<Row> entries;
        if (request.mode() == Mode.CONTACTS) {
            List<DirectoryEntry> found = runtime.getContactService().getContacts(
                    request.query(), PAGE_SIZE + 1, request.offset());
            entries = found.stream().map(entry -> new Row(entry.nodeId(), entry.label(),
                    entry.directlyConnected() ? "Directly connected" : "Contact")).toList();
        } else {
            List<ConversationSummary> found = runtime.getChatService().getConversations(
                    PAGE_SIZE + 1, request.offset(), request.mode() == Mode.ARCHIVE);
            entries = found.stream().map(entry -> new Row(entry.peerId(), entry.label(),
                    (entry.pinned() ? "Pinned · " : "")
                    + (entry.unreadCount() > 0 ? entry.unreadCount() + " unread · " : "")
                    + preview(entry.lastMessage()))).toList();
        }
        List<ConversationMessage> history = request.peerId() == null ? List.of()
                : runtime.getChatService().getConversationHistory(
                        request.peerId(), PAGE_SIZE + 1, request.historyOffset());
        boolean more = entries.size() > PAGE_SIZE;
        boolean older = history.size() > PAGE_SIZE;
        return new Snapshot(List.copyOf(entries.subList(0, Math.min(PAGE_SIZE, entries.size()))),
                more, List.copyOf(history.subList(older ? 1 : 0, history.size())), older,
                runtime.getConnectedPeerCount());
    }

    private void render(Request request, Snapshot snapshot) {
        status.setText("");
        connection.setText(snapshot.connected() + " directly connected peers · port " + session.port());
        page.setText(Integer.toString(request.offset() / PAGE_SIZE + 1));
        previous.setSensitive(request.offset() > 0);
        next.setSensitive(snapshot.more());
        older.setSensitive(request.peerId() != null && snapshot.older());
        newer.setSensitive(request.peerId() != null && request.historyOffset() > 0);

        if (last == null || lastRequest.mode() != request.mode()
                || !last.rows().equals(snapshot.rows()) || !Objects.equals(lastRequest.peerId(), request.peerId())) {
            clear(rows);
            for (Row row : snapshot.rows()) {
                Button button = Button.withLabel(shortText(row.label(), 48) + "\n" + row.detail());
                button.setTooltipText(row.peerId());
                button.setHexpand(true);
                if (row.peerId().equals(selected)) button.addCssClass("suggested-action");
                button.onClicked(() -> select(row));
                rows.append(button);
            }
            if (snapshot.rows().isEmpty()) rows.append(new Label("No entries"));
        }

        if (last == null || !Objects.equals(lastRequest.peerId(), request.peerId())
                || lastRequest.historyOffset() != request.historyOffset()
                || !last.history().equals(snapshot.history())) {
            clear(messages);
            if (request.peerId() == null) {
                messages.append(new Label("Choose a chat or contact."));
            } else if (snapshot.history().isEmpty()) {
                messages.append(new Label("No messages on this page."));
            } else {
                for (ConversationMessage message : snapshot.history()) addMessage(message);
            }
        }
        last = snapshot;
        lastRequest = request;
    }

    private void addMessage(ConversationMessage message) {
        Box bubble = new Box(Orientation.VERTICAL, 3);
        bubble.setHalign(message.outgoing() ? Align.END : Align.START);
        Label text = new Label(message.text() == null ? "" : message.text());
        text.setWrap(true);
        text.setMaxWidthChars(56);
        text.setSelectable(true);
        text.setHalign(Align.START);
        if (message.attachment() != null) {
            Label file = new Label("File: " + message.attachment().fileName());
            file.setWrap(true);
            file.setMaxWidthChars(56);
            bubble.append(file);
        }
        bubble.append(text);
        Label meta = new Label(TIME.format(Instant.ofEpochMilli(message.createdAt()))
                + (message.outgoing() ? " · " + message.status() : "")
                + (message.edited() ? " · edited" : ""));
        meta.addCssClass("dim-label");
        bubble.append(meta);
        messages.append(bubble);
    }

    private static String preview(ConversationMessage message) {
        if (message == null) return "";
        String text = message.attachment() != null ? "File: " + message.attachment().fileName() : message.text();
        return shortText(text, 40);
    }

    private static String shortText(String value, int max) {
        if (value == null) return "";
        String clean = value.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]", " ");
        int length = clean.codePointCount(0, clean.length());
        return length <= max ? clean : clean.substring(0, clean.offsetByCodePoints(0, max)) + "…";
    }

    private static void clear(Box box) {
        while (box.getFirstChild() != null) box.remove(box.getFirstChild());
    }
}
