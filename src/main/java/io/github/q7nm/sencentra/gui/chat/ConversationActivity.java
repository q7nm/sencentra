package io.github.q7nm.sencentra.gui.chat;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.lang.foreign.Arena;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.gnome.glib.GLib;
import org.gnome.graphene.Rect;
import org.gnome.gtk.Box;
import org.gnome.gtk.Label;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Widget;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;

final class ConversationActivity {

    static final String TYPING_LABEL = tr("Typing…");
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final AtomicBoolean closed;
    private final Supplier<String> selectedPeer;
    private final Label typing;
    private final Consumer<Set<String>> typingChanged;
    private Set<String> previouslyVisibleUnread = Set.of();
    private boolean readPending;
    private long nextReadAt;
    private final AtomicBoolean conversationWork = new AtomicBoolean();
    private final AtomicReference<String> conversationIntent = new AtomicReference<>();
    private final AtomicReference<String> profileIntent = new AtomicReference<>();
    private long nextProfilePoll;
    private final LinkedHashMap<String, Long> conversationAttempts = new LinkedHashMap<>();
    private CompletionStage<?> conversationPreparation;
    private final AtomicReference<String> typingIntent = new AtomicReference<>();
    private final AtomicBoolean typingWork = new AtomicBoolean();
    private String typingPeer;
    private String preparationPeer;
    private long preparationAt;
    private CompletableFuture<Void> typingPreparation;

    ConversationActivity(NodeRuntime runtime, ExecutorService worker, AtomicBoolean closed,
            Supplier<String> selectedPeer, Label typing, Consumer<Set<String>> typingChanged) {
        this.runtime = runtime;
        this.worker = worker;
        this.closed = closed;
        this.selectedPeer = selectedPeer;
        this.typing = typing;
        this.typingChanged = typingChanged;
    }

    void select(String peer, boolean active) {
        previouslyVisibleUnread = Set.of();
        conversationIntent.set(active ? peer : null);
        profileIntent.set(peer);
        nextProfilePoll = 0;
        requestConversationWork();
    }

    void clearFocus() {
        conversationIntent.set(null);
        profileIntent.set(null);
        runtime.getNotificationService().setFocusedPeer(null);
    }

    void tick(String selected, boolean active, boolean currentPage, ScrolledWindow historyScroll, Widget content,
            List<ConversationMessage> history, Map<String, Box> messageWidgets) {
        conversationIntent.set(active ? selected : null);
        if (selected != null && System.nanoTime() - nextProfilePoll >= 0) {
            nextProfilePoll = System.nanoTime() + 5_000_000_000L;
            requestConversationWork();
        }

        var adjustment = historyScroll.getVadjustment();
        boolean atBottom = currentPage
                && adjustment.getUpper() - adjustment.getPageSize() - adjustment.getValue() <= 24;
        runtime.getNotificationService().setFocusedPeer(atBottom ? selected : null);

        if (selected == null || !currentPage || adjustment.getPageSize() <= 0) {
            previouslyVisibleUnread = Set.of();
            return;
        }
        if (!content.getMapped() || content.getHeight() <= 0) {
            previouslyVisibleUnread = Set.of();
            return;
        }
        var visible = new HashSet<String>();
        try (Arena arena = Arena.ofConfined()) {
            var bounds = new Rect(arena);
            double height = content.getHeight(), top = 0;
            double width = content.getWidth(), left = 0;
            for (var message : history) {
                if (!message.unread() || message.outgoing())
                    continue;
                var widget = messageWidgets.get(message.messageId());
                if (widget == null || !widget.getMapped() || !widget.computeBounds(content, bounds))
                    continue;
                double overlap = Math.min(top + height, bounds.getY() + bounds.getHeight())
                        - Math.max(top, bounds.getY());
                double horizontal = Math.min(left + width, bounds.getX() + bounds.getWidth())
                        - Math.max(left, bounds.getX());
                if (horizontal > 0 && bounds.getHeight() > 0 && overlap >= Math.min(height, bounds.getHeight()) * 0.6)
                    visible.add(message.messageId());
            }
        }
        List<String> read = visible.stream().filter(previouslyVisibleUnread::contains).toList();
        previouslyVisibleUnread = Set.copyOf(visible);
        if (readPending || read.isEmpty() || System.nanoTime() - nextReadAt < 0)
            return;
        String peer = selected;
        readPending = true;
        try {
            worker.execute(() -> {
                boolean failed = false;
                try {
                    if (!closed.get() && peer.equals(conversationIntent.get()))
                        runtime.getChatService().markRead(peer, read);
                } catch (Exception exception) {
                    failed = true;
                }
                boolean retry = failed;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    readPending = false;
                    if (!closed.get() && retry)
                        nextReadAt = System.nanoTime() + 2_000_000_000L;
                    return false;
                });
            });
        } catch (RejectedExecutionException exception) {
            readPending = false;
        }
    }

    private void requestConversationWork() {
        if (closed.get() || !conversationWork.compareAndSet(false, true))
            return;
        try {
            worker.execute(() -> {
                try {
                    String peer = profileIntent.get();
                    if (closed.get() || peer == null || runtime.getBlockedPeers().contains(peer))
                        return;
                    if (conversationPreparation != null && !conversationPreparation.toCompletableFuture().isDone())
                        return;
                    long now = System.nanoTime();
                    Long previous = conversationAttempts.get(peer);
                    if (previous != null && now - previous < 60_000_000_000L)
                        return;
                    if (conversationAttempts.size() >= 128 && !conversationAttempts.containsKey(peer))
                        conversationAttempts.remove(conversationAttempts.keySet().iterator().next());
                    conversationAttempts.put(peer, now);
                    conversationPreparation = runtime.requestPeerProfile(peer);
                } catch (RuntimeException _) {
                } finally {
                    conversationWork.set(false);
                }
            });
        } catch (RejectedExecutionException exception) {
            conversationWork.set(false);
        }
    }

    void updateTyping(String peer) {
        typingIntent.set(peer);
        requestTypingWork();
    }

    void requestTypingWork() {
        if (closed.get() || !typingWork.compareAndSet(false, true))
            return;
        try {
            worker.execute(() -> {
                try {
                    processTyping();
                } finally {
                    typingWork.set(false);
                }
            });
        } catch (RejectedExecutionException exception) {
            typingWork.set(false);
        }
    }

    private void processTyping() {
        if (closed.get())
            return;
        String peer = typingIntent.get();
        var chat = runtime.getChatService();
        if (peer != null && (!runtime.getPrivacyPreferences().typing() || runtime.getBlockedPeers().contains(peer))) {
            peer = null;
        }
        if (typingPeer != null && !typingPeer.equals(peer))
            stopTypingOnWorker();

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

        Set<String> incoming = Set.copyOf(chat.getTypingPeers());
        if (closed.get())
            return;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            if (!closed.get()) {
                String peerId = selectedPeer.get();
                boolean visible = peerId != null && incoming.contains(peerId);
                UiUpdates.text(typing, visible ? TYPING_LABEL : "");
                UiUpdates.visible(typing, visible);
                typingChanged.accept(incoming);
            }
            return false;
        });
    }

    void stopTypingOnWorker() {
        if (typingPeer != null) {
            runtime.getChatService().setTyping(typingPeer, false);
            typingPeer = null;
        }
    }
}
