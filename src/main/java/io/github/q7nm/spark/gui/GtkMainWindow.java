package io.github.q7nm.spark.gui;

import io.github.q7nm.spark.app.AppEvent;
import io.github.q7nm.spark.app.FileOperations;
import io.github.q7nm.spark.files.image.ImageCompression;
import io.github.q7nm.spark.messaging.model.FileAttachment;
import org.gnome.gtk.FileDialog;
import org.gnome.gtk.ProgressBar;
import java.nio.file.Path;
import java.net.URI;
import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.messaging.model.ConversationMessage;
import io.github.q7nm.spark.messaging.model.ConversationSummary;
import io.github.q7nm.spark.peer.DirectoryEntry;
import org.gnome.glib.GLib;
import org.gnome.gdk.ModifierType;
import org.gnome.gtk.EventControllerKey;
import org.gnome.gtk.PropagationPhase;
import org.gnome.gtk.TextView;
import org.gnome.gtk.TextIter;
import org.gnome.gtk.WrapMode;
import java.lang.foreign.Arena;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;
import java.util.LinkedHashMap;
import java.util.Map;
import org.gnome.gtk.Align;
import org.gnome.gtk.ApplicationWindow;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Paned;
import org.gnome.pango.EllipsizeMode;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Set;

final class GtkMainWindow {
    private static final int PAGE_SIZE = 50;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd MMM HH:mm")
            .withZone(ZoneId.systemDefault());

    private enum Mode { CHATS, CONTACTS, ARCHIVE, DISCOVERED }

    private record Row(String peerId, String label, String detail) {}
    private record Request(Mode mode, String query, int offset, String peerId, int historyOffset) {}
    private record Snapshot(List<Row> rows, boolean more, List<ConversationMessage> history,
                            boolean older, int connected, List<FileOperations.Snapshot> operations, String profileName, String peerLabel, String peerStatus) {}

    private final ApplicationWindow window;
    private final GtkApplication.Session session;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final GtkPanels panels;
    private final Label self = new Label("");
    private final Button peerDetails = Button.withLabel("Contact / chat");
    private final Button searchChat = Button.withLabel("Search chat");
    private String highlightedMessage;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean idleScheduled = new AtomicBoolean();
    private final Box rows = new Box(Orientation.VERTICAL, 4);
    private final Box messages = new Box(Orientation.VERTICAL, 8);
    private ScrolledWindow historyScroll;
    private final Map<String, Box> messageWidgets = new LinkedHashMap<>();
    private final Map<String, AttachmentWidgets> attachmentWidgets = new LinkedHashMap<>();
    private final AtomicBoolean fileDirty = new AtomicBoolean();
    private long scrollGeneration;
    private Double pendingScroll;
    private boolean pendingBottom;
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
    private final Button addContact = Button.withLabel("Add contact");
    private final Box manualContact = new Box(Orientation.VERTICAL, 4);
    private final Entry contactId = new Entry();
    private final Entry contactName = new Entry();
    private final Entry contactHost = new Entry();
    private final Entry contactPort = new Entry();
    private final Button saveContact = Button.withLabel("Save contact");
    private final TextView composer = new TextView();
    private final Button send = Button.withLabel("Send");
    private final Button sendFile = Button.withLabel("Send file");
    private final Button sendImage = Button.withLabel("Compress image");
    private final ProgressBar localProgress = new ProgressBar();
    private boolean choosingFile;
    private FileDialog activeFileDialog;
    private final Label peerProfileStatus = new Label("");
    private Set<String> previouslyVisibleUnread = Set.of();
    private boolean readPending;
    private long nextReadAt;
    private final AtomicBoolean conversationWork = new AtomicBoolean();
    private final AtomicReference<String> conversationIntent = new AtomicReference<>();
    private final AtomicReference<String> profileIntent = new AtomicReference<>();
    private long nextProfilePoll;
    private final LinkedHashMap<String, Long> conversationAttempts = new LinkedHashMap<>();
    private CompletionStage<?> conversationPreparation;
    private final Label typing = new Label("");
    private final Label context = new Label("");
    private final Label actionStatus = new Label("");
    private final Button cancelContext = Button.withLabel("Cancel");
    private final Button confirm = Button.withLabel("Confirm");
    private final Map<String, Draft> drafts = new LinkedHashMap<>();
    private record Draft(String text, String reply, String edit, String original, String description) {}
    private String replyId, editId, originalDraft, description = "";
    private Runnable confirmation;
    private boolean actionPending, programmaticChange;
    private long lastInput;
    private final AtomicReference<String> typingIntent = new AtomicReference<>();
    private final AtomicBoolean typingWork = new AtomicBoolean();
    private String typingPeer;
    private String preparationPeer;
    private long preparationAt;
    private java.util.concurrent.CompletableFuture<Void> typingPreparation;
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
        this.panels = new GtkPanels(window, runtime, worker, this::refresh);
    }

    void show() {
        window.setDefaultSize(1080, 720);
        Paned root = new Paned(Orientation.HORIZONTAL);
        root.setMarginTop(12);
        root.setMarginBottom(12);
        root.setMarginStart(12);
        root.setMarginEnd(12);

        Box sidebar = new Box(Orientation.VERTICAL, 8);
        sidebar.setSizeRequest(180, -1);
        sidebar.setMarginEnd(6);
        connection.setWrap(true);
        connection.setWrapMode(org.gnome.pango.WrapMode.WORD_CHAR);
        connection.setWidthChars(1);
        connection.setMaxWidthChars(24);
        connection.setHalign(Align.START);
        self.setWrapMode(org.gnome.pango.WrapMode.WORD_CHAR);
        self.setWidthChars(1);
        self.setMaxWidthChars(24);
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
        sidebar.append(addContact);
        search.setPlaceholderText("Search contacts");
        search.setMaxLength(256);
        search.setWidthChars(8);
        search.setMaxWidthChars(18);
        search.setVisible(false);
        sidebar.append(search);
        sidebar.append(scroll(rows));
        Label manualTitle = new Label("Or add a node manually");
        manualTitle.setHalign(Align.START);
        manualContact.append(manualTitle);
        contactId.setPlaceholderText("Node ID (64 hex characters)");
        contactId.setMaxLength(64);
        manualContact.append(contactId);
        contactName.setPlaceholderText("Local nickname (optional)");
        contactName.setMaxLength(64);
        manualContact.append(contactName);
        contactHost.setPlaceholderText("IP or hostname (optional)");
        contactHost.setMaxLength(255);
        manualContact.append(contactHost);
        contactPort.setPlaceholderText("Peer TCP port (default 57725)");
        contactPort.setMaxLength(5);
        manualContact.append(contactPort);
        manualContact.append(saveContact);
        for (Entry entry : List.of(contactId,contactName,contactHost,contactPort)) {
            entry.setWidthChars(8);
            entry.setMaxWidthChars(18);
        }
        manualContact.setVisible(false);
        sidebar.append(manualContact);
        Box pagination = new Box(Orientation.HORIZONTAL, 4);
        pagination.append(previous);
        pagination.append(page);
        pagination.append(next);
        sidebar.append(pagination);
        String profile = session.profileName();
        self.setText(profile == null || profile.isBlank() ? "Local profile" : profile);
        self.setWrap(true);
        self.setHalign(Align.START);
        sidebar.append(self);
        Button profileButton = Button.withLabel("My profile");
        profileButton.onClicked(() -> { if (!actionPending && !choosingFile) panels.profile(); });
        sidebar.append(profileButton);
        Button searchAll = Button.withLabel("Search history");
        searchAll.onClicked(() -> { if (!actionPending && !choosingFile) panels.search(null, this::jumpTo); });
        sidebar.append(searchAll);
        Button settings = Button.withLabel("Settings");
        settings.onClicked(() -> { if (!actionPending && !choosingFile) panels.settings(); });
        sidebar.append(settings);
        Button quit = Button.withLabel("Quit SPARK");
        quit.onClicked(window::close);
        sidebar.append(quit);
        root.setStartChild(sidebar);

        Box chat = new Box(Orientation.VERTICAL, 8);
        chat.setHexpand(true);
        chat.setMarginStart(6);
        header.addCssClass("title-2");
        header.setWrap(true);
        header.setHalign(Align.START);
        chat.append(header);
        peerProfileStatus.setHalign(Align.START);
        peerProfileStatus.setWrap(true);
        peerProfileStatus.setVisible(false);
        chat.append(peerProfileStatus);
        typing.setHalign(Align.START);
        typing.addCssClass("accent");
        typing.setVisible(false);
        chat.append(typing);
        Box historyPages = new Box(Orientation.HORIZONTAL, 4);
        historyPages.append(older);
        historyPages.append(newer);
        historyPages.append(peerDetails);
        historyPages.append(searchChat);
        peerDetails.onClicked(() -> { if (selected != null && !actionPending && !choosingFile) panels.contact(selected); });
        searchChat.onClicked(() -> { if (selected != null && !actionPending && !choosingFile) panels.search(selected, this::jumpTo); });
        chat.append(historyPages);
        historyScroll = scroll(messages);
        chat.append(historyScroll);
        status.setWrap(true);
        chat.append(status);
        Box contextBar = new Box(Orientation.HORIZONTAL, 4);
        context.setWrap(true);
        context.setHexpand(true);
        context.setHalign(Align.START);
        contextBar.append(context);
        contextBar.append(confirm);
        contextBar.append(cancelContext);
        chat.append(contextBar);
        composer.setWrapMode(WrapMode.WORD_CHAR);
        ScrolledWindow input = new ScrolledWindow();
        input.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
        input.setOverlayScrolling(false);
        input.setSizeRequest(-1, 84);
        input.setChild(composer);
        Box composeRow = new Box(Orientation.HORIZONTAL, 6);
        input.setHexpand(true);
        composeRow.append(input);
        composeRow.append(send);
        composeRow.append(sendFile);
        composeRow.append(sendImage);
        chat.append(composeRow);
        localProgress.setShowText(true);
        localProgress.setText(" ");
        localProgress.setFraction(0);
        chat.append(localProgress);
        actionStatus.setWrap(true);
        chat.append(actionStatus);
        send.onClicked(this::submit);
        sendFile.onClicked(() -> chooseFile(false));
        sendImage.onClicked(() -> chooseFile(true));
        confirm.onClicked(() -> {
            Runnable action = confirmation;
            if (action == null || actionPending) return;
            confirmation = null;
            updateComposer();
            action.run();
        });
        cancelContext.onClicked(this::cancelAction);
        composer.getBuffer().onChanged(() -> {
            if (!programmaticChange) {
                lastInput = System.nanoTime();
                updateTyping();
            }
            updateComposer();
        });
        EventControllerKey keys = new EventControllerKey();
        keys.setPropagationPhase(PropagationPhase.CAPTURE);
        keys.onKeyPressed((key, code, modifiers) -> {
            if ((key == 0xff0d || key == 0xff8d)
                    && !modifiers.contains(ModifierType.SHIFT_MASK)
                    && !modifiers.contains(ModifierType.CONTROL_MASK)
                    && !modifiers.contains(ModifierType.ALT_MASK)) {
                submit();
                return true;
            }
            return false;
        });
        composer.addController(keys);
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT, 200, () -> {
            if (closed.get()) return false;
            if (fileDirty.getAndSet(false)) refresh();
            return true;
        });
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 500, () -> {
            if (closed.get()) return false;
            updateTyping();
            updateConversationActivity();
            return true;
        });
        updateComposer();
        root.setEndChild(chat);
        root.setResizeStartChild(false);
        root.setResizeEndChild(true);
        root.setShrinkStartChild(false);
        root.setShrinkEndChild(false);
        root.setWideHandle(true);
        root.setPosition(260);
        window.setChild(root);

        chats.onClicked(() -> switchMode(Mode.CHATS));
        contacts.onClicked(() -> switchMode(Mode.CONTACTS));
        archive.onClicked(() -> switchMode(Mode.ARCHIVE));
        addContact.onClicked(() -> switchMode(Mode.DISCOVERED));
        saveContact.onClicked(this::saveManualContact);
        contactPort.onActivate(this::saveManualContact);
        search.onChanged(() -> { offset = 0; refresh(); });
        previous.onClicked(() -> { offset = Math.max(0, offset - PAGE_SIZE); refresh(); });
        next.onClicked(() -> { offset += PAGE_SIZE; refresh(); });
        older.onClicked(() -> { historyOffset += PAGE_SIZE; refresh(); });
        newer.onClicked(() -> { historyOffset = Math.max(0, historyOffset - PAGE_SIZE); refresh(); });
        window.onCloseRequest(() -> {
            stopTyping();
            conversationIntent.set(null);
            profileIntent.set(null);
            runtime.getNotificationService().setFocusedPeer(null);
            closed.set(true);
            unsubscribe.run();
            worker.execute(this::stopTypingOnWorker);
            return false;
        });
        unsubscribe = runtime.subscribe(event -> {
            if (event instanceof AppEvent.TypingChanged) {
                requestTypingWork();
            }
            if (event instanceof AppEvent.ConversationsChanged || event instanceof AppEvent.DirectoryChanged
                    || event instanceof AppEvent.NetworkChanged || event instanceof AppEvent.ProfileChanged) {
                invalidate();
            }
            if (event instanceof AppEvent.FileTransfersChanged || event instanceof AppEvent.FileOperationsChanged) {
                fileDirty.set(true);
            }
        });
        switchMode(Mode.CHATS);
    }

    private static void compactLabel(Label label) {
        label.setEllipsize(EllipsizeMode.END);
        label.setWidthChars(1);
        label.setMaxWidthChars(24);
        label.setHalign(Align.START);
    }

    private static ScrolledWindow scroll(Box child) {
        ScrolledWindow scrolled = new ScrolledWindow();
        scrolled.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
        scrolled.setOverlayScrolling(false);
        scrolled.setHexpand(true);
        scrolled.setVexpand(true);
        scrolled.setChild(child);
        return scrolled;
    }

    private void switchMode(Mode nextMode) {
        mode = nextMode;
        offset = 0;
        search.setVisible(mode == Mode.CONTACTS || mode == Mode.DISCOVERED);
        search.setPlaceholderText(mode == Mode.DISCOVERED ? "Search discovered nodes" : "Search contacts");
        manualContact.setVisible(mode == Mode.DISCOVERED);
        addContact.setSensitive(mode != Mode.DISCOVERED && !actionPending);
        chats.setSensitive(mode != Mode.CHATS);
        contacts.setSensitive(mode != Mode.CONTACTS);
        archive.setSensitive(mode != Mode.ARCHIVE);
        refresh();
    }

    private void saveManualContact() {
        if (actionPending) return;
        String id = contactId.getText().strip().toLowerCase(java.util.Locale.ROOT);
        String name = contactName.getText().strip();
        String host = contactHost.getText().strip();
        String portText = contactPort.getText().strip();
        Integer port = null;
        if (!id.matches("[0-9a-f]{64}") || id.equals(session.nodeId())) {
            actionStatus.setText("Enter the other node's 64-character Node ID.");
            return;
        }
        if (name.length() > 64 || name.chars().anyMatch(Character::isISOControl)) {
            actionStatus.setText("Invalid nickname.");
            return;
        }
        if (host.isEmpty() && !portText.isEmpty()) {
            actionStatus.setText("Enter the peer address when specifying a port.");
            return;
        }
        if (!host.isEmpty()) {
            try {
                port = portText.isEmpty() ? io.github.q7nm.spark.config.NetworkLimits.DEFAULT_PORT
                        : Integer.parseInt(portText);
                if (port < 1 || port > 65535 || host.length() > 255
                        || host.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException e) {
                actionStatus.setText("Invalid peer address or TCP port.");
                return;
            }
        }
        saveNewContact(id, name.isEmpty() ? null : name, host.isEmpty() ? null : host,
                port, name.isEmpty() ? id : name);
    }

    private void saveNewContact(String id, String name, String host, Integer port, String label) {
        if (actionPending || closed.get()) return;
        perform(() -> {
            try {
                var service = runtime.getContactService();
                service.addContact(id, name);
                if (host != null) service.setManualAddress(id, host, port);
                try {
                    service.resolveContact(id);
                } catch (RuntimeException ignored) {
                }
                return java.util.concurrent.CompletableFuture.completedFuture(null);
            } catch (Exception exception) {
                return java.util.concurrent.CompletableFuture.failedFuture(exception);
            }
        }, "Contact saved. Messages can be queued even when the peer is offline.", () -> {
            contactId.setText("");
            contactName.setText("");
            contactHost.setText("");
            contactPort.setText("");
            search.setText("");
            switchMode(Mode.CONTACTS);
            select(new Row(id, label, "Contact"));
        });
    }

    private void select(Row row) {
        if (actionPending || choosingFile) return;
        if (Objects.equals(selected, row.peerId()) && historyOffset == 0) return;
        if (!Objects.equals(selected, row.peerId())) {
            if (!saveDraft()) return;
            stopTyping();
            confirmation = null;
            Draft draft = drafts.remove(row.peerId());
            replyId = draft == null ? null : draft.reply();
            editId = draft == null ? null : draft.edit();
            originalDraft = draft == null ? null : draft.original();
            description = draft == null ? "" : draft.description();
            setComposer(draft == null ? "" : draft.text());
        }
        highlightedMessage = null;
        selected = row.peerId();
        previouslyVisibleUnread = Set.of();
        peerProfileStatus.setVisible(false);
        conversationIntent.set(window.isActive() && !panels.isOpen() ? selected : null);
        profileIntent.set(selected);
        nextProfilePoll = 0;
        requestConversationWork();
        lastInput = 0;
        actionStatus.setText("");
        updateComposer();
        selectedLabel = row.label();
        historyOffset = 0;
        header.setText(selectedLabel);
        typing.setVisible(false);
        requestTypingWork();
        clear(messages);
        messageWidgets.clear();
        attachmentWidgets.clear();
        pendingScroll = null;
        scrollGeneration++;
        refresh();
    }

    private void jumpTo(GtkPanels.Jump target) {
        if (closed.get() || actionPending || choosingFile) return;
        select(new Row(target.peer(), target.label(), ""));
        if (!Objects.equals(selected, target.peer())) return;
        highlightedMessage = target.messageId();
        historyOffset = target.offset();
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
        return new Request(mode, mode == Mode.CONTACTS || mode == Mode.DISCOVERED ? search.getText() : "", offset, selected, historyOffset);
    }

    private void refresh() {
        if (closed.get()) return;
        if (loading) {
            dirty = true;
            return;
        }
        loading = true;
        dirty = false;
        Request requested = request();
        if (!requested.equals(lastRequest)) {
            previous.setSensitive(false);
            next.setSensitive(false);
            older.setSensitive(false);
            newer.setSensitive(false);
        }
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
        if (request.mode() == Mode.CONTACTS || request.mode() == Mode.DISCOVERED) {
            List<DirectoryEntry> found = request.mode() == Mode.CONTACTS
                    ? runtime.getContactService().getContacts(request.query(), PAGE_SIZE + 1, request.offset())
                    : runtime.getContactService().searchDiscovered(request.query(), PAGE_SIZE + 1, request.offset());
            entries = found.stream().map(entry -> new Row(entry.nodeId(), entry.label(),
                    entry.directlyConnected() ? "Directly connected" : request.mode() == Mode.DISCOVERED ? "Known node" : "Contact")).toList();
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
                runtime.getConnectedPeerCount(), runtime.getFileOperations().operations(), runtime.getProfileName(),
                request.peerId() == null ? null : runtime.getPeerLabel(request.peerId()),
                request.peerId() == null ? null : runtime.getCachedPeerProfile(request.peerId())
                        .map(io.github.q7nm.spark.app.profile.ProfileDetails::status).orElse(null));
    }

    private void render(Request request, Snapshot snapshot) {
        status.setText("");
        renderLocalProgress(snapshot.operations());
        self.setText(snapshot.profileName() == null || snapshot.profileName().isBlank() ? "Local profile" : snapshot.profileName());
        if (request.peerId() != null && snapshot.peerLabel() != null) {
            selectedLabel = snapshot.peerLabel();
            header.setText(selectedLabel);
        }
        peerProfileStatus.setText(snapshot.peerStatus() == null ? "" : snapshot.peerStatus());
        peerProfileStatus.setVisible(snapshot.peerStatus() != null && !snapshot.peerStatus().isBlank());
        connection.setText(snapshot.connected() + " connected peers\nTCP " + session.port());
        page.setText(Integer.toString(request.offset() / PAGE_SIZE + 1));
        previous.setSensitive(request.offset() > 0);
        next.setSensitive(snapshot.more());
        older.setSensitive(request.peerId() != null && snapshot.older());
        newer.setSensitive(request.peerId() != null && request.historyOffset() > 0);

        if (last == null || lastRequest.mode() != request.mode()
                || !last.rows().equals(snapshot.rows()) || !Objects.equals(lastRequest.peerId(), request.peerId())) {
            clear(rows);
            for (Row row : snapshot.rows()) {
                Button button = new Button();
                Box contents = new Box(Orientation.VERTICAL, 2);
                Label title = new Label((request.mode() == Mode.DISCOVERED ? "+ " : "") + shortText(row.label(), 48));
                Label detail = new Label(row.detail().replace('\n', ' '));
                compactLabel(title);
                compactLabel(detail);
                detail.addCssClass("dim-label");
                contents.append(title);
                contents.append(detail);
                button.setChild(contents);
                button.setTooltipText(row.label() + "\n" + row.peerId());
                button.setHexpand(true);
                if (row.peerId().equals(selected)) button.addCssClass("suggested-action");
                button.onClicked(() -> {
                    if (request.mode() == Mode.DISCOVERED) saveNewContact(row.peerId(), null, null, null, row.label());
                    else select(row);
                });
                rows.append(button);
            }
            if (snapshot.rows().isEmpty()) rows.append(new Label(request.mode() == Mode.DISCOVERED ? "No discovered nodes. Add manually below." : "No entries"));
        }

        if (last == null || !Objects.equals(lastRequest.peerId(), request.peerId())
                || lastRequest.historyOffset() != request.historyOffset()
                || !last.history().equals(snapshot.history())) {
            updateHistory(request, snapshot.history());
        }
        for (var entry : messageWidgets.entrySet()) {
            if (entry.getKey().equals(highlightedMessage)) entry.getValue().addCssClass("accent");
            else entry.getValue().removeCssClass("accent");
        }
        last = snapshot;
        lastRequest = request;
        updateComposer();
    }

    private void updateHistory(Request request, List<ConversationMessage> history) {
        boolean samePage = lastRequest != null && Objects.equals(lastRequest.peerId(), request.peerId())
                && lastRequest.historyOffset() == request.historyOffset();
        var adjustment = historyScroll.getVadjustment();
        double position = pendingScroll != null && samePage ? pendingScroll : adjustment.getValue();
        boolean bottom = samePage && pendingScroll != null ? pendingBottom
                : samePage ? adjustment.getUpper() - adjustment.getPageSize() - position <= 24
                : request.historyOffset() == 0;
        if (!samePage || history.isEmpty() || messageWidgets.isEmpty()) {
            clear(messages);
            messageWidgets.clear();
        attachmentWidgets.clear();
            if (request.peerId() == null) messages.append(new Label("Choose a chat or contact."));
            else if (history.isEmpty()) messages.append(new Label("No messages on this page."));
        }
        if (!history.isEmpty()) {
            var old = new java.util.HashMap<String, ConversationMessage>();
            if (samePage && last != null) for (var message : last.history()) old.put(message.messageId(), message);
            var ids = history.stream().map(ConversationMessage::messageId).collect(java.util.stream.Collectors.toSet());
            var iterator = messageWidgets.entrySet().iterator();
            while (iterator.hasNext()) {
                var item = iterator.next();
                if (!ids.contains(item.getKey())) {
                    messages.remove(item.getValue());
                    attachmentWidgets.remove(item.getKey());
                    iterator.remove();
                }
            }
            Box previous = null;
            for (var message : history) {
                String id = message.messageId();
                Box widget = messageWidgets.get(id);
                var prior = old.get(id);
                var attachment = attachmentWidgets.get(id);
                if (widget != null && attachment != null && canUpdateAttachment(prior, message)) {
                    attachment.update(message.attachment());
                } else if (widget == null || !message.equals(prior)) {
                    attachmentWidgets.remove(id);
                    Box replacement = createMessage(message);
                    if (widget != null) messages.remove(widget);
                    messages.insertChildAfter(replacement, previous);
                    messageWidgets.put(id, replacement);
                    widget = replacement;
                } else if (!Objects.equals(widget.getPrevSibling(), previous)) {
                    messages.reorderChildAfter(widget, previous);
                }
                previous = widget;
            }
        }
        pendingScroll = samePage ? position : 0.0;
        pendingBottom = bottom;
        long generation = ++scrollGeneration;
        GLib.idleAdd(GLib.PRIORITY_LOW, () -> {
            if (closed.get() || generation != scrollGeneration || pendingScroll == null) return false;
            var value = historyScroll.getVadjustment();
            double max = Math.max(value.getLower(), value.getUpper() - value.getPageSize());
            value.setValue(pendingBottom ? max : Math.max(value.getLower(), Math.min(pendingScroll, max)));
            pendingScroll = null;
            return false;
        });
    }

    private Box createMessage(ConversationMessage message) {
        Box bubble = new Box(Orientation.VERTICAL, 3);
        bubble.setHalign(message.outgoing() ? Align.END : Align.START);
        Label text = new Label(message.text() == null ? "" : message.text());
        text.setWrap(true);
        text.setMaxWidthChars(56);
        text.setSelectable(true);
        text.setHalign(Align.START);
        if (message.attachment() != null) {
            var attachment = new AttachmentWidgets(message);
            attachmentWidgets.put(message.messageId(), attachment);
            bubble.append(attachment.info);
        }
        bubble.append(text);
        Label meta = new Label(TIME.format(Instant.ofEpochMilli(message.createdAt()))
                + (message.outgoing() ? " · " + message.status() : "")
                + (message.edited() ? " · edited" : ""));
        meta.addCssClass("dim-label");
        bubble.append(meta);
        if (message.replyToMessageId() != null) {
            Label reply = new Label("Reply to " + shortText(message.replyToMessageId(), 12));
            reply.addCssClass("dim-label");
            bubble.prepend(reply);
        }
        if (message.forwarded()) bubble.prepend(new Label("Forwarded"));
        if (message.attachment() == null) {
            Box actions = new Box(Orientation.HORIZONTAL, 3);
            addAction(actions, "Reply", () -> chooseReply(message));
            addAction(actions, "Forward", () -> { if (current(message)) panels.forward(message); });
            if (message.outgoing()) {
                addAction(actions, "Edit", () -> chooseEdit(message));
                if ("EXPIRED".equals(message.status())) {
                    addAction(actions, "Retry", () -> perform(() -> runtime.getChatService()
                            .retryText(message.peerId(), message.messageId()), "Message queued for retry.", () -> {}));
                }
            }
            addAction(actions, "Delete locally", () -> chooseDelete(message, false));
            if (message.outgoing()) addAction(actions, "Delete for all", () -> chooseDelete(message, true));
            bubble.append(actions);
        } else {
            bubble.append(attachmentWidgets.get(message.messageId()).actions);
        }
        return bubble;
    }

    private static String bytes(long value) {
        if (value < 1024) return value + " B";
        if (value < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f KiB", value / 1024.0);
        return String.format(java.util.Locale.ROOT, "%.1f MiB", value / (1024.0 * 1024));
    }

    private static boolean canUpdateAttachment(ConversationMessage old, ConversationMessage next) {
        return old != null && old.attachment() != null && next.attachment() != null
                && old.messageId().equals(next.messageId())
                && Objects.equals(old.text(), next.text()) && Objects.equals(old.status(), next.status())
                && old.revision() == next.revision() && old.outgoing() == next.outgoing()
                && old.forwarded() == next.forwarded()
                && Objects.equals(old.replyToMessageId(), next.replyToMessageId())
                && old.attachment().transferId().equals(next.attachment().transferId());
    }

    private final class AttachmentWidgets {
        final Box info = new Box(Orientation.VERTICAL, 3);
        final Box actions = new Box(Orientation.HORIZONTAL, 3);
        final Label name = new Label("");
        final Label state = new Label("");
        final Label pauseOwner = new Label(" ");
        final ProgressBar progress = new ProgressBar();
        final Label local = new Label(" ");
        final Button accept = Button.withLabel("Accept");
        final Button reject = Button.withLabel("Reject");
        final Button toggle = Button.withLabel("Pause");
        final Button cancel = Button.withLabel("Cancel transfer");
        final Button export = Button.withLabel("Save as…");
        final Button remove = Button.withLabel("Remove copy");
        final Button retry = Button.withLabel("Retry");
        final Button forward = Button.withLabel("Forward");
        final Button previewImage = Button.withLabel("Preview");
        FileAttachment file;

        AttachmentWidgets(ConversationMessage message) {
            String id = message.attachment().transferId();
            var files = runtime.getFileOperations();
            name.setWrap(true);
            name.setMaxWidthChars(56);
            state.setWrap(true);
            pauseOwner.setWrap(true);
            local.setWrap(true);
            progress.setShowText(true);
            info.append(name);
            info.append(state);
            info.append(pauseOwner);
            info.append(progress);
            info.append(local);

            addAction(actions, "Reply", () -> chooseReply(message));
            if (message.outgoing()) addAction(actions, "Edit caption", () -> chooseEdit(message));
            for (Button button : List.of(accept, reject, toggle, cancel, export, remove, retry, forward, previewImage)) actions.append(button);
            forward.onClicked(() -> {
                if (current(message) && !choosingFile && file.localCopyAvailable()) panels.forward(message);
            });
            previewImage.onClicked(() -> {
                if (current(message) && !choosingFile && GtkPanels.previewable(file)) panels.preview(message);
            });
            accept.onClicked(() -> { if (file.canDecide()) fileAction(() -> files.decide(id, true), "File accepted."); });
            reject.onClicked(() -> { if (file.canDecide()) confirmFile("Reject this file?", () -> files.decide(id, false), "File rejected."); });
            toggle.onClicked(() -> {
                if (file.canResume()) fileAction(() -> files.resume(id), "Local pause released.");
                else if (file.canPause()) fileAction(() -> files.pause(id), "Transfer paused locally.");
            });
            cancel.onClicked(() -> { if (file.canCancel()) confirmFile("Cancel this transfer?", () -> files.cancel(id), "Transfer cancelled."); });
            export.onClicked(() -> {
                if (file.canExport()) chooseExport(new ConversationMessage(message.messageId(), message.peerId(),
                        message.sourceId(), message.text(), message.createdAt(), message.status(), message.outgoing(),
                        message.unread(), message.replyToMessageId(), message.revision(), file, message.forwarded()));
            });
            remove.onClicked(() -> { if (file.delivered() && file.localCopyAvailable())
                confirmFile("Remove the local stored copy? Exported files and history are retained.",
                        () -> files.remove(id), "Local copy removed."); });
            retry.onClicked(() -> { if (file.outgoing() && "EXPIRED".equals(file.state()) && file.localCopyAvailable())
                fileAction(() -> files.retry(message.peerId(), id), "New file offer queued."); });
            toggle.setSizeRequest(92, -1);
            update(message.attachment());
        }

        void update(FileAttachment next) {
            file = next;
            name.setText("File: " + file.fileName());
            state.setText(file.phase().toString());
            pauseOwner.setText(file.phase() != FileAttachment.Phase.PAUSED ? " "
                    : file.localPaused() && file.remotePaused() ? "Paused by both sides"
                    : file.localPaused() ? "Paused by you" : "Paused by the other peer");
            double fraction = file.size() == 0 ? 0 : (double) file.confirmedBytes() / file.size();
            progress.setFraction(file.delivered() ? 1 : Math.min(0.99, fraction));
            progress.setText(file.delivered() ? "Verified delivery · " + bytes(file.size())
                    : file.phase() == FileAttachment.Phase.VERIFYING ? "Awaiting verification"
                    : bytes(file.confirmedBytes()) + " / " + bytes(file.size()));
            local.setText(file.delivered() && !file.localCopyAvailable() ? "Local copy unavailable"
                    : file.exported() ? "Saved previously" : " ");
            accept.setVisible(file.canDecide());
            reject.setVisible(file.canDecide());
            toggle.setVisible(file.canPause() || file.canResume());
            toggle.setLabel(file.localPaused() ? "Resume" : "Pause");
            cancel.setVisible(file.canCancel());
            export.setVisible(file.canExport());
            remove.setVisible(file.delivered() && file.localCopyAvailable());
            retry.setVisible(file.outgoing() && "EXPIRED".equals(file.state()) && file.localCopyAvailable());
            forward.setVisible(file.localCopyAvailable() && (file.outgoing() || file.delivered()));
            previewImage.setVisible(GtkPanels.previewable(file));
        }
    }

    private void fileAction(Supplier<? extends FileOperations.Operation<?>> operation, String message) {
        perform(() -> operation.get().completion(), message, () -> {});
    }

    private void confirmFile(String prompt, Supplier<? extends FileOperations.Operation<?>> operation, String message) {
        if (actionPending || choosingFile) return;
        cancelAction();
        context.setText(prompt);
        confirmation = () -> fileAction(operation, message);
        updateComposer();
    }

    private static Path localPath(org.gnome.gio.File file) {
        if (file == null) throw new IllegalArgumentException("No file selected");
        URI uri = URI.create(file.getUri());
        if (!"file".equalsIgnoreCase(uri.getScheme())) throw new IllegalArgumentException("Choose a local file");
        return Path.of(uri);
    }

    private void chooseFile(boolean compressed) {
        if (selected == null || actionPending || choosingFile || editId != null || confirmation != null) return;
        String peer = selected, reply = replyId, caption = composeText();
        FileDialog dialog = new FileDialog();
        dialog.setTitle(compressed ? "Choose PNG or JPEG to compress and send" : "Choose file to send as original");
        dialog.setModal(true);
        activeFileDialog = dialog;
        choosingFile = true;
        updateComposer();
        dialog.open(window, null, result -> {
            Path source = null;
            try {
                source = localPath(dialog.openFinish(result));
            } catch (org.javagi.base.GErrorException dismissed) {
            } catch (IllegalArgumentException invalid) {
                if (!closed.get()) actionStatus.setText("Choose a local file.");
            } finally {
                activeFileDialog = null;
                choosingFile = false;
            }
            if (closed.get()) return;
            updateComposer();
            if (source == null || !Objects.equals(selected, peer)) return;
            Path chosen = source;
            stopTyping();
            perform(() -> {
                var files = runtime.getFileOperations();
                return (compressed ? files.offerImage(peer, chosen, ImageCompression.Mode.COMPRESSED, caption, reply)
                        : files.offer(peer, chosen, caption, reply)).completion();
            }, "File offer queued.", () -> {
                setComposer("");
                replyId = editId = originalDraft = null;
                description = "";
                historyOffset = 0;
            });
        });
    }

    private void chooseExport(ConversationMessage message) {
        if (!current(message) || choosingFile || !message.attachment().canExport()) return;
        FileAttachment file = message.attachment();
        FileDialog dialog = new FileDialog();
        dialog.setTitle("Save verified file");
        dialog.setModal(true);
        String name = file.fileName();
        if (name != null && !name.isBlank() && !name.equals(".") && !name.equals("..")
                && name.chars().noneMatch(c -> c == '/' || c == '\\' || Character.isISOControl(c))) {
            dialog.setInitialName(name);
        }
        activeFileDialog = dialog;
        choosingFile = true;
        updateComposer();
        dialog.save(window, null, result -> {
            Path destination = null;
            try {
                destination = localPath(dialog.saveFinish(result));
            } catch (org.javagi.base.GErrorException dismissed) {
            } catch (IllegalArgumentException invalid) {
                if (!closed.get()) actionStatus.setText("Choose a local destination.");
            } finally {
                activeFileDialog = null;
                choosingFile = false;
            }
            if (closed.get()) return;
            updateComposer();
            if (destination == null || !current(message)) return;
            Path chosen = destination;
            fileAction(() -> runtime.getFileOperations().export(file.transferId(), chosen), "Verified file saved.");
        });
    }

    private void renderLocalProgress(List<FileOperations.Snapshot> operations) {
        if (operations.isEmpty()) {
            localProgress.setFraction(0);
            localProgress.setText(" ");
            return;
        }
        FileOperations.Snapshot operation = operations.getFirst();
        if (operation.determinate() && operation.totalBytes() > 0) {
            localProgress.setFraction((double) operation.processedBytes() / operation.totalBytes());
        } else {
            localProgress.pulse();
        }
        localProgress.setText(operation.kind() + " · " + operation.phase()
                + (operation.determinate() ? " · " + bytes(operation.processedBytes())
                        + " / " + bytes(operation.totalBytes()) : ""));
    }

    private void addAction(Box box, String label, Runnable action) {
        Button button = Button.withLabel(label);
        button.onClicked(() -> {
            if (!actionPending && !choosingFile) action.run();
        });
        box.append(button);
    }

    private String composeText() {
        try (Arena arena = Arena.ofConfined()) {
            TextIter start = new TextIter(arena);
            TextIter end = new TextIter(arena);
            var buffer = composer.getBuffer();
            buffer.getStartIter(start);
            buffer.getEndIter(end);
            return buffer.getText(start, end, true);
        }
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
        if (selected == null) return true;
        String text = composeText();
        if (text.isEmpty() && replyId == null && editId == null) {
            drafts.remove(selected);
            return true;
        }
        if (!drafts.containsKey(selected) && drafts.size() >= 64) {
            actionStatus.setText("Too many open drafts. Send or clear this draft before switching.");
            return false;
        }
        drafts.put(selected, new Draft(text, replyId, editId, originalDraft, description));
        return true;
    }

    private void updateComposer() {
        boolean enabled = selected != null && !actionPending && !choosingFile;
        peerDetails.setSensitive(enabled);
        searchChat.setSensitive(enabled);
        sendFile.setSensitive(enabled && editId == null && confirmation == null);
        sendImage.setSensitive(enabled && editId == null && confirmation == null);
        composer.setSensitive(enabled);
        addContact.setSensitive(mode != Mode.DISCOVERED && !actionPending);
        saveContact.setSensitive(!actionPending);
        send.setSensitive(enabled && !composeText().isBlank() && confirmation == null);
        send.setLabel(editId == null ? "Send" : "Save edit");
        confirm.setVisible(confirmation != null);
        confirm.setSensitive(enabled);
        cancelContext.setVisible(confirmation != null || editId != null || replyId != null);
        cancelContext.setSensitive(enabled);
        if (confirmation == null) context.setText(description);

    }

    private boolean current(ConversationMessage message) {
        return !actionPending && Objects.equals(selected, message.peerId());
    }

    private void chooseReply(ConversationMessage message) {
        if (!current(message)) return;
        cancelAction();
        replyId = message.messageId();
        description = "Reply: " + preview(message);
        updateComposer();
        composer.grabFocus();
    }

    private void chooseEdit(ConversationMessage message) {
        if (!current(message) || !message.outgoing()) return;
        cancelAction();
        originalDraft = composeText();
        editId = message.messageId();
        description = "Editing: " + preview(message);
        setComposer(message.text() == null ? "" : message.text());
        updateComposer();
        composer.grabFocus();
    }

    private void cancelAction() {
        if (actionPending) return;
        if (confirmation != null) {
            confirmation = null;
        } else {
            if (editId != null) setComposer(originalDraft == null ? "" : originalDraft);
            replyId = editId = originalDraft = null;
            description = "";
        }
        updateComposer();
    }

    private void chooseDelete(ConversationMessage message, boolean everyone) {
        if (!current(message)) return;
        cancelAction();
        context.setText(everyone ? "Delete this message for everyone? Remote deletion is best effort."
                : "Delete this message from this device?");
        confirmation = () -> perform(() -> runtime.getChatService().deleteMessage(
                message.peerId(), message.messageId(), everyone), "Deletion requested.", () -> {});
        updateComposer();
    }

    private void submit() {
        if (selected == null || actionPending || choosingFile || confirmation != null) return;
        String text = composeText();
        if (text.isBlank()) return;
        if (text.length() > 262144) {
            actionStatus.setText("Message is too long.");
            return;
        }
        String peer = selected, reply = replyId, edit = editId;
        stopTyping();
        perform(() -> edit == null ? runtime.getChatService().sendMessage(peer, text, reply)
                        : runtime.getChatService().editMessage(peer, edit, text),
                edit == null ? "Message queued." : "Edit queued.", () -> {
                    setComposer(edit == null ? "" : originalDraft == null ? "" : originalDraft);
                    replyId = editId = originalDraft = null;
                    description = "";
                    historyOffset = 0;
                    lastInput = 0;
                });
    }

    private void perform(Supplier<? extends CompletionStage<?>> action, String success, Runnable after) {
        if (actionPending || choosingFile || closed.get()) return;
        actionPending = true;
        updateComposer();
        actionStatus.setText("Working…");
        worker.execute(() -> {
            try {
                action.get().whenComplete((value, error) -> finishAction(
                        error == null && !Boolean.FALSE.equals(value), success, after));
            } catch (Exception exception) {
                finishAction(false, success, after);
            }
        });
    }

    private void finishAction(boolean success, String message, Runnable after) {
        if (closed.get()) return;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            if (closed.get()) return false;
            actionPending = false;
            if (success) after.run();
            actionStatus.setText(success ? message : "Operation failed. Check message state and settings; retry if appropriate.");
            updateComposer();
            refresh();
            return false;
        });
    }

    private void updateConversationActivity() {
        boolean active = !closed.get() && window.isActive() && !panels.isOpen()
                && !choosingFile && selected != null;
        conversationIntent.set(active ? selected : null);
        if (selected != null && System.nanoTime() - nextProfilePoll >= 0) {
            nextProfilePoll = System.nanoTime() + 5_000_000_000L;
            requestConversationWork();
        }

        boolean currentPage = active && last != null && lastRequest != null
                && Objects.equals(lastRequest.peerId(), selected)
                && lastRequest.historyOffset() == historyOffset && pendingScroll == null;
        var adjustment = historyScroll.getVadjustment();
        boolean atBottom = currentPage && historyOffset == 0
                && adjustment.getUpper() - adjustment.getPageSize() - adjustment.getValue() <= 24;
        runtime.getNotificationService().setFocusedPeer(atBottom ? selected : null);

        if (!currentPage || adjustment.getPageSize() <= 0) {
            previouslyVisibleUnread = Set.of();
            return;
        }
        var viewport = historyScroll.getChild();
        if (viewport == null || viewport.getHeight() <= 0 || !viewport.getMapped()) {
            previouslyVisibleUnread = Set.of();
            return;
        }
        var visible = new java.util.HashSet<String>();
        try (Arena arena = Arena.ofConfined()) {
            var bounds = new org.gnome.graphene.Rect(arena);
            double height = viewport.getHeight(), width = viewport.getWidth();
            for (var message : last.history()) {
                if (!message.unread() || message.outgoing()) continue;
                var widget = messageWidgets.get(message.messageId());
                if (widget == null || !widget.getMapped() || !widget.computeBounds(viewport, bounds)) continue;
                double overlap = Math.min(height, bounds.getY() + bounds.getHeight()) - Math.max(0, bounds.getY());
                double horizontal = Math.min(width, bounds.getX() + bounds.getWidth()) - Math.max(0, bounds.getX());
                if (horizontal > 0 && bounds.getHeight() > 0
                        && overlap >= Math.min(height, bounds.getHeight()) * 0.6)
                    visible.add(message.messageId());
            }
        }
        List<String> read = visible.stream().filter(previouslyVisibleUnread::contains).toList();
        previouslyVisibleUnread = Set.copyOf(visible);
        if (readPending || read.isEmpty() || System.nanoTime() - nextReadAt < 0) return;
        String peer = selected;
        readPending = true;
        try {
            worker.execute(() -> {
                boolean failed = false;
                try {
                    if (!closed.get() && peer.equals(conversationIntent.get()))
                        runtime.getChatService().markRead(peer, read);
                } catch (Exception exception) { failed = true; }
                boolean retry = failed;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    readPending = false;
                    if (!closed.get() && retry) nextReadAt = System.nanoTime() + 2_000_000_000L;
                    return false;
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException exception) { readPending = false; }
    }

    private void requestConversationWork() {
        if (closed.get() || !conversationWork.compareAndSet(false,true)) return;
        try {
            worker.execute(() -> {
                try {
                    String peer = profileIntent.get();
                    if (closed.get() || peer == null || runtime.getBlockedPeers().contains(peer)) return;
                    if (conversationPreparation != null && !conversationPreparation.toCompletableFuture().isDone()) return;
                    long now = System.nanoTime();
                    Long previous = conversationAttempts.get(peer);
                    if (previous != null && now - previous < 60_000_000_000L) return;
                    if (conversationAttempts.size() >= 128 && !conversationAttempts.containsKey(peer))
                        conversationAttempts.remove(conversationAttempts.keySet().iterator().next());
                    conversationAttempts.put(peer, now);
                    conversationPreparation = runtime.requestPeerProfile(peer);
                } catch (RuntimeException ignored) {
                } finally { conversationWork.set(false); }
            });
        } catch (java.util.concurrent.RejectedExecutionException exception) { conversationWork.set(false); }
    }

    private void updateTyping() {
        String peer = selected;
        boolean active = peer != null && window.isActive() && !actionPending
                && !choosingFile && editId == null && lastInput != 0
                && System.nanoTime() - lastInput < 3_000_000_000L && !composeText().isBlank();
        typingIntent.set(active ? peer : null);
        requestTypingWork();
    }

    private void requestTypingWork() {
        if (closed.get() || !typingWork.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                try {
                    processTyping();
                } finally {
                    typingWork.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException exception) {
            typingWork.set(false);
        }
    }

    private void processTyping() {
        if (closed.get()) return;
        String peer = typingIntent.get();
        var chat = runtime.getChatService();
        if (peer != null && (!runtime.getPrivacyPreferences().typing()
                || runtime.getBlockedPeers().contains(peer))) {
            peer = null;
        }
        if (typingPeer != null && !typingPeer.equals(peer)) stopTypingOnWorker();

        if (peer != null) {
            if (!chat.hasSecureSession(peer) || chat.findRoute(peer).isEmpty()) {
                long now = System.nanoTime();
                if ((typingPreparation == null || typingPreparation.isDone())
                        && (!peer.equals(preparationPeer) || now - preparationAt >= 5_000_000_000L)) {
                    preparationPeer = peer;
                    preparationAt = now;
                    typingPreparation = chat.prepareConversation(peer);
                }
            } else if (peer.equals(typingIntent.get()) && !closed.get()) {
                typingPeer = peer;
                chat.setTyping(peer, true);
            }
        }

        Set<String> incoming = chat.getTypingPeers();
        if (closed.get()) return;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            if (!closed.get()) {
                boolean visible = selected != null && incoming.contains(selected);
                typing.setText(visible ? "Typing…" : "");
                typing.setVisible(visible);
            }
            return false;
        });
    }

    private void stopTypingOnWorker() {
        if (typingPeer != null) {
            runtime.getChatService().setTyping(typingPeer, false);
            typingPeer = null;
        }
    }

    private void stopTyping() {
        lastInput = 0;
        typingIntent.set(null);
        requestTypingWork();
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
