package io.github.q7nm.sencentra.app;

import io.github.q7nm.sencentra.app.privacy.PrivacyService;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.HistoryExport;
import io.github.q7nm.sencentra.messaging.model.HistorySearchPage;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import io.github.q7nm.sencentra.app.offline.OfflineDeliveryService;
import io.github.q7nm.sencentra.concurrent.ShutdownWait;

import io.github.q7nm.sencentra.messaging.MessagingService;
import io.github.q7nm.sencentra.messaging.typing.TypingService;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.messaging.model.HistoryWindow;
import io.github.q7nm.sencentra.messaging.model.ConversationSummary;
import java.sql.SQLException;
import io.github.q7nm.sencentra.routing.Route;
import io.github.q7nm.sencentra.routing.RouteDiscoveryService;
import io.github.q7nm.sencentra.routing.RouteProbeService;
import io.github.q7nm.sencentra.routing.RoutingTable;
import io.github.q7nm.sencentra.security.session.E2ESessionCoordinator;

import java.io.IOException;
import java.util.Optional;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

public final class ChatService implements AutoCloseable {

    private final RouteDiscoveryService routeDiscoveryService;
    private final RoutingTable routingTable;
    private final RouteProbeService routeProbeService;
    private final E2ESessionCoordinator sessionCoordinator;
    private final MessagingService messagingService;
    private final OfflineDeliveryService offlineDelivery;
    private final TypingService typingService;
    private final Function<String, CompletableFuture<Boolean>> directConnectionAttempt;

    private final ScheduledExecutorService outbox = Executors.newSingleThreadScheduledExecutor(
            task -> ShutdownWait.newWorker(task, "sencentra-outbox"));
    private final RecipientOutbox outboxDeliveries = new RecipientOutbox(8);
    private final AtomicBoolean started = new AtomicBoolean();
    private final BoundedTasks mutations = new BoundedTasks("sencentra-chat-mutations", 1, 32);
    private volatile boolean closed;
    private final ExecutorService historyWorker = Executors.newSingleThreadExecutor(
            task -> ShutdownWait.newWorker(task, "sencentra-history-search"));
    private final Object historyLock = new Object();
    private CompletableFuture<?> historyPending;

    private final ConcurrentMap<String, Preparation> pendingPreparations = new ConcurrentHashMap<>();

    private static final class Preparation {
        private final CompletableFuture<Void> future = new CompletableFuture<>();
        private boolean refresh;

        Preparation(boolean refresh) {
            this.refresh = refresh;
        }
    }

    public ChatService(
            RouteDiscoveryService routeDiscoveryService,
            RoutingTable routingTable,
            RouteProbeService routeProbeService,
            E2ESessionCoordinator sessionCoordinator,
            MessagingService messagingService,
            OfflineDeliveryService offlineDelivery,
            TypingService typingService,
            Function<String, CompletableFuture<Boolean>> directConnectionAttempt) {

        if (routeDiscoveryService == null || routingTable == null
                || routeProbeService == null || sessionCoordinator == null
                || messagingService == null || offlineDelivery == null || typingService == null
                || directConnectionAttempt == null) {
            throw new IllegalArgumentException("Dependencies must not be null");
        }

        this.routeDiscoveryService = routeDiscoveryService;
        this.routingTable = routingTable;
        this.routeProbeService = routeProbeService;
        this.sessionCoordinator = sessionCoordinator;
        this.messagingService = messagingService;
        this.offlineDelivery = offlineDelivery;
        this.typingService = typingService;
        this.directConnectionAttempt = directConnectionAttempt;
    }

    public void start() {
        if (closed)
            throw new IllegalStateException("Chat service is closed");
        if (started.compareAndSet(false, true)) {
            outbox.scheduleWithFixedDelay(this::processOutbox, 0, 1, TimeUnit.SECONDS);
        }
    }

    public CompletableFuture<Void> prepareConversation(String destinationId) {
        return prepareConversation(destinationId, false);
    }

    private CompletableFuture<Void> prepareConversation(String destinationId, boolean refreshSession) {
        validateNodeId(destinationId);
        if (closed)
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Chat service is closed"));

        Preparation preparation = new Preparation(refreshSession);
        synchronized (pendingPreparations) {
            if (closed)
                return CompletableFuture.failedFuture(new IllegalStateException("Chat service is closed"));
            var existing = pendingPreparations.get(destinationId);
            if (existing != null) {
                existing.refresh |= refreshSession;
                return existing.future.copy();
            }
            if (pendingPreparations.size() >= 128)
                return CompletableFuture.failedFuture(
                        new RejectedExecutionException("Conversation preparation limit reached"));
            pendingPreparations.put(destinationId, preparation);
        }
        preparation.future.orTimeout(45, TimeUnit.SECONDS)
                .whenComplete((value, error) -> pendingPreparations.remove(destinationId, preparation));
        try {
            ensureRoute(destinationId)
                    .thenCompose(route -> {
                        boolean cached = sessionCoordinator.hasSession(destinationId);
                        synchronized (pendingPreparations) {
                            if (closed || preparation.future.isDone())
                                return CompletableFuture.failedFuture(new CancellationException());
                            if (!preparation.refresh && cached) {
                                // A later forced request must start a new preparation, not join this result.
                                pendingPreparations.remove(destinationId, preparation);
                                return CompletableFuture.completedFuture(null);
                            }
                        }

                        try {
                            return sessionCoordinator.establishSession(destinationId);
                        } catch (Exception exception) {
                            return CompletableFuture.failedFuture(exception);
                        }
                    })
                    .whenComplete((ignored, error) -> {
                        pendingPreparations.remove(destinationId, preparation);

                        if (error == null) {
                            preparation.future.complete(null);
                        } else {
                            preparation.future.completeExceptionally(unwrap(error));
                        }
                    });
        } catch (RuntimeException e) {
            preparation.future.completeExceptionally(e);
        }

        return preparation.future.copy();
    }

    public CompletableFuture<String> sendMessage(
            String destinationId,
            String text) {
        return sendMessage(destinationId, text, null);
    }

    public CompletableFuture<String> sendMessage(String destinationId, String text,
            String replyToMessageId) {
        return sendMessage(destinationId, text, replyToMessageId, false);
    }

    public CompletableFuture<String> sendMessage(String destinationId, String text,
            String replyToMessageId, boolean markEarlierRead) {

        validateNodeId(destinationId);

        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Message must not be empty");
        }

        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("Chat service is closed"));
        }

        return mutations.submit(() -> {
            try {
                return messagingService.enqueueMessage(destinationId, text, replyToMessageId, markEarlierRead);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        });
    }

    public CompletionStage<String> retryText(String peer, String id) {
        validateNodeId(peer);
        return submitHistory(() -> messagingService.retryText(peer, id));
    }

    public CompletionStage<String> forwardText(String peer, String id, String destination) {
        validateNodeId(peer);
        validateNodeId(destination);
        return submitHistory(() -> messagingService.forwardText(peer, id, destination));
    }

    public void configurePrivacy(PrivacyService.Preferences next)
            throws Exception {
        messagingService.configurePrivacy(next);
    }

    public void blockPeer(String peer, boolean blocked) throws Exception {
        messagingService.blockPeer(peer, blocked);
        if (blocked)
            typingService.clearPeer(peer);
    }

    public CompletableFuture<Boolean> setTyping(String peerId, boolean active) {
        validateNodeId(peerId);
        if (closed)
            return CompletableFuture.completedFuture(false);
        return typingService.setTyping(peerId, active);
    }

    public Set<String> getTypingPeers() {
        return typingService.activePeers();
    }

    public CompletableFuture<Long> editMessage(String destinationId, String messageId, String text) {
        validateNodeId(destinationId);
        if (closed)
            return CompletableFuture.failedFuture(new IllegalStateException("Chat service is closed"));
        return mutations.submit(() -> {
            try {
                return messagingService.editMessage(destinationId, messageId, text);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        });
    }

    public CompletableFuture<Boolean> deleteMessage(String peerId, String messageId, boolean forEveryone) {
        validateNodeId(peerId);
        if (closed)
            return CompletableFuture.failedFuture(new IllegalStateException("Chat service is closed"));
        return mutations.submit(() -> {
            try {
                return messagingService.deleteMessage(peerId, messageId, forEveryone);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        });
    }

    private void processOutbox() {
        if (closed)
            return;

        try {
            try {
                messagingService.queuePendingReadReceipt();
            } catch (Exception exception) {
                System.err.println("[sencentra] Read receipt queue deferred: " + exception.getClass().getSimpleName());
            }
            var connected = routeDiscoveryService.connectedPeerIds();
            outboxDeliveries.refreshReachability(connected, routingTable.reachableDestinations(connected),
                    recipients -> messagingService.wakePendingRecipients(recipients, System.currentTimeMillis()));
            outboxDeliveries.dispatch(
                    excluded -> messagingService.findNextPending(System.currentTimeMillis(), excluded),
                    this::deliverPending);
        } catch (Exception exception) {
            if (!closed)
                System.err.println("[sencentra] Outbox dispatch error: " + exception.getMessage());
        }
    }

    private void deliverPending(Message message) {
        if (closed || Thread.currentThread().isInterrupted())
            return;
        try {
            long now = System.currentTimeMillis();
            if (!messagingService.reserveAttempt(
                    message.messageId(), now, now + 60_000)) {
                return;
            }

            if (!messagingService.allowPendingSend(message))
                return;
            try {
                prepareConversation(message.destinationId(), message.encryptedPayload().length > 0)
                        .get(45, TimeUnit.SECONDS);

                if (!closed && !Thread.currentThread().isInterrupted()
                        && messagingService.allowPendingSend(message)) {
                    messagingService.sendQueuedMessage(message);
                }
            } catch (InterruptedException exception) {
                throw exception;
            } catch (Exception directFailure) {
                if (closed || Thread.currentThread().isInterrupted()
                        || !messagingService.allowPendingSend(message))
                    return;
                Throwable cause = directFailure;
                for (int depth = 0; depth < 8 && cause.getCause() != null
                        && cause.getCause() != cause; depth++) {
                    cause = cause.getCause();
                }
                System.err.println("[sencentra] Outbox direct attempt failed for "
                        + message.destinationId() + ": " + cause.getClass().getSimpleName()
                        + (cause.getMessage() == null ? "" : ": " + cause.getMessage()));
                Message pending = message;
                var placement = offlineDelivery.place(message, () -> !closed && !Thread.currentThread().isInterrupted()
                        && messagingService.allowPendingSend(pending));
                long retryDelay = placement.isPresent() ? 120_000L : 15_000L;
                messagingService.deferAttempt(message.messageId(),
                        System.currentTimeMillis() + retryDelay);
                if (placement.isPresent())
                    messagingService.notifyConversationsChanged();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (Exception exception) {
            if (!closed && !Thread.currentThread().isInterrupted()) {
                try {
                    messagingService.deferAttempt(message.messageId(),
                            System.currentTimeMillis() + 15_000);
                } catch (Exception storageError) {
                    System.err.println("[sencentra] Outbox storage error: " + storageError.getMessage());
                }
            } else if (!closed) {
                System.err.println("[sencentra] Outbox error: " + exception.getMessage());
            }
        }
    }

    @Override
    public void close() {
        CompletableFuture<?> abandoned;
        synchronized (historyLock) {
            closed = true;
            abandoned = historyPending;
            historyPending = null;
            historyWorker.shutdownNow();
        }
        if (abandoned != null)
            abandoned.completeExceptionally(new CancellationException("Chat service closed"));
        outbox.shutdownNow();
        outboxDeliveries.close();
        mutations.close();
        List<CompletableFuture<Void>> preparations;
        synchronized (pendingPreparations) {
            preparations = pendingPreparations.values().stream().map(item -> item.future).toList();
            pendingPreparations.clear();
        }
        preparations.forEach(
                f -> f.completeExceptionally(new CancellationException("Chat service closed")));
    }

    public boolean awaitTermination(long millis) throws InterruptedException {
        return ShutdownWait.awaitAll(millis, mutations::awaitTermination,
                ShutdownWait.executor(historyWorker), ShutdownWait.executor(outbox),
                outboxDeliveries::awaitTermination);
    }

    public Optional<Route> findRoute(String destinationId) {
        validateNodeId(destinationId);
        return routingTable.findRoute(destinationId);
    }

    public boolean hasSecureSession(String destinationId) {
        validateNodeId(destinationId);
        return sessionCoordinator.hasSession(destinationId);
    }

    public CompletionStage<HistorySearchPage> searchHistory(
            String peerId, String query, int limit,
            HistorySearchPage.Cursor before) {
        return submitHistory(() -> messagingService.searchHistory(peerId, query, limit, before));
    }

    public CompletionStage<HistoryExport.Result> exportHistory(
            String peerId, Path destination,
            HistoryExport.Format format, boolean confirmPlaintext) {
        return submitHistory(() -> messagingService.exportHistory(peerId, destination, format, confirmPlaintext));
    }

    private <T> CompletionStage<T> submitHistory(Callable<T> action) {
        var result = new CompletableFuture<T>();
        synchronized (historyLock) {
            if (closed || historyPending != null) {
                result.completeExceptionally(new IllegalStateException(
                        closed ? "Chat service is closed" : "History operation already pending"));
                return result.minimalCompletionStage();
            }
            historyPending = result;
            try {
                historyWorker.execute(() -> {
                    Runnable complete;
                    try {
                        T value = action.call();
                        complete = () -> result.complete(value);
                    } catch (Throwable e) {
                        complete = () -> result.completeExceptionally(e);
                    }
                    synchronized (historyLock) {
                        if (historyPending != result)
                            return;
                        historyPending = null;
                    }
                    complete.run();
                });
            } catch (RejectedExecutionException e) {
                historyPending = null;
                result.completeExceptionally(e);
            }
        }
        return result.minimalCompletionStage();
    }

    public List<ConversationMessage> getConversationHistory(
            String peerId,
            int limit) throws Exception {
        validateNodeId(peerId);
        return messagingService.getConversationHistory(peerId, limit);
    }

    public List<ConversationMessage> getConversationHistory(String peerId, int limit, int offset)
            throws Exception {
        validateNodeId(peerId);
        return messagingService.getConversationHistory(peerId, limit, offset);
    }

    public List<ConversationMessage> getConversationHistoryPrefix(String peerId, int limit) throws Exception {
        validateNodeId(peerId);
        return messagingService.getConversationHistoryPrefix(peerId, limit);
    }

    public Optional<ConversationMessage> latestEditableMessage(String peerId) throws Exception {
        validateNodeId(peerId);
        return messagingService.latestEditableMessage(peerId);
    }

    public HistoryWindow getHistoryWindow(String peerId, int limit, String anchor, String fallback, int newerCount)
            throws Exception {
        validateNodeId(peerId);
        return messagingService.getHistoryWindow(peerId, limit, anchor, fallback, newerCount);
    }

    public boolean hasHistoryMessage(String peerId, String messageId) throws SQLException {
        validateNodeId(peerId);
        return messagingService.hasHistoryMessage(peerId, messageId);
    }

    public CompletionStage<Integer> clearHistory(String peerId, boolean confirmed) {
        validateNodeId(peerId);
        return submitHistory(() -> messagingService.clearHistory(peerId, confirmed));
    }

    public CompletionStage<Void> setConversationState(String peerId,
            MessageStorage.ConversationState state) {
        validateNodeId(peerId);
        return submitHistory(() -> {
            messagingService.setConversationState(peerId, state);
            return null;
        });
    }

    public MessageStorage.ConversationState conversationState(String peerId)
            throws SQLException {
        validateNodeId(peerId);
        return messagingService.conversationState(peerId);
    }

    public long archivedUnreadCount() throws SQLException {
        return messagingService.archivedUnreadCount();
    }

    public List<ConversationSummary> getConversations(int limit, int offset, boolean archived) throws Exception {
        return messagingService.getConversations(limit, offset, archived);
    }

    public List<ConversationSummary> getConversationsPrefix(int limit, boolean archived) throws Exception {
        return messagingService.getConversationsPrefix(limit, archived);
    }

    public List<ConversationSummary> getConversationsPrefix(int limit, boolean archived, Set<String> priority)
            throws Exception {
        return messagingService.getConversationsPrefix(limit, archived, priority);
    }

    public List<ConversationSummary> searchConversations(String query, int limit, int offset) throws Exception {
        return messagingService.searchConversations(query, limit, offset);
    }

    public List<ConversationSummary> getConversations(int limit, int offset) throws Exception {
        return messagingService.getConversations(limit, offset);
    }

    public int markRead(String peerId, List<String> messageIds) throws SQLException {
        validateNodeId(peerId);
        return messagingService.markRead(peerId, List.copyOf(messageIds));
    }

    public int markConversationRead(String peerId) throws SQLException {
        validateNodeId(peerId);
        return messagingService.markConversationRead(peerId);
    }

    private CompletableFuture<Route> ensureRoute(String destinationId) {
        return directConnectionAttempt.apply(destinationId)
                .handle((connected, error) -> {
                    routeDiscoveryService.findDirectRoute(destinationId);
                    return destinationId;
                })
                .thenCompose(this::ensureRoutedRoute);
    }

    private CompletableFuture<Route> ensureRoutedRoute(String destinationId) {
        return probeCandidates(destinationId).thenCompose(route -> {
            if (route.isPresent()) {
                return CompletableFuture.completedFuture(route.get());
            }

            return routeDiscoveryService.discoverRouteAsync(destinationId)
                    .thenCompose(discovered -> probeCandidates(destinationId))
                    .thenCompose(verified -> verified
                            .map(CompletableFuture::completedFuture)
                            .orElseGet(() -> CompletableFuture.failedFuture(
                                    new IOException("No reachable route found"))));
        });
    }

    private CompletableFuture<Optional<Route>> probeCandidates(String destinationId) {
        List<Route> candidates = routingTable.findRoutes(destinationId);
        if (candidates.isEmpty())
            return CompletableFuture.completedFuture(Optional.empty());

        List<CompletableFuture<Boolean>> checks = candidates.stream()
                .map(this::checkCandidate).toList();

        return CompletableFuture.allOf(checks.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> {
                    Set<List<String>> verified = new HashSet<>();
                    for (int i = 0; i < candidates.size(); i++) {
                        if (checks.get(i).join())
                            verified.add(candidates.get(i).path());
                    }
                    return routingTable.findRoutes(destinationId).stream()
                            .filter(route -> verified.contains(route.path()))
                            .findFirst();
                });
    }

    private CompletableFuture<Boolean> checkCandidate(Route route) {
        try {
            return routeProbeService.probeRoute(route).handle((reachable, error) -> {
                boolean success = error == null && Boolean.TRUE.equals(reachable);
                if (!success)
                    routingTable.removeRoute(route);
                return success;
            });
        } catch (IOException | RuntimeException exception) {
            return CompletableFuture.completedFuture(false);
        }
    }

    private void validateNodeId(String nodeId) {
        if (nodeId == null || !NodeIdentity.isCanonicalId(nodeId)) {
            throw new IllegalArgumentException("Invalid destination node ID");
        }
    }

    private Throwable unwrap(Throwable error) {
        Throwable current = error;

        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }

        return current;
    }
}
