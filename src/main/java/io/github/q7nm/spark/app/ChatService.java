package io.github.q7nm.spark.app;

import io.github.q7nm.spark.messaging.MessagingService;
import io.github.q7nm.spark.messaging.Message;
import io.github.q7nm.spark.messaging.ReceivedMessage;
import io.github.q7nm.spark.messaging.ConversationMessage;
import io.github.q7nm.spark.messaging.ConversationSummary;
import java.sql.SQLException;
import io.github.q7nm.spark.routing.Route;
import io.github.q7nm.spark.routing.RouteDiscoveryService;
import io.github.q7nm.spark.routing.RouteProbeService;
import io.github.q7nm.spark.routing.RoutingTable;
import io.github.q7nm.spark.security.E2ESessionCoordinator;

import java.io.IOException;
import java.util.Optional;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

public final class ChatService implements AutoCloseable {

    private static final Pattern NODE_ID_PATTERN = Pattern.compile("[0-9a-f]{64}");

    private final RouteDiscoveryService routeDiscoveryService;
    private final RoutingTable routingTable;
    private final RouteProbeService routeProbeService;
    private final E2ESessionCoordinator sessionCoordinator;
    private final MessagingService messagingService;
    private final Function<String, CompletableFuture<Boolean>> directConnectionAttempt;

    private final ScheduledExecutorService outbox = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "spark-outbox");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile boolean closed;

    private final ConcurrentMap<String, CompletableFuture<Void>> pendingPreparations =
            new ConcurrentHashMap<>();

    public ChatService(
            RouteDiscoveryService routeDiscoveryService,
            RoutingTable routingTable,
            RouteProbeService routeProbeService,
            E2ESessionCoordinator sessionCoordinator,
            MessagingService messagingService,
            Function<String, CompletableFuture<Boolean>> directConnectionAttempt) {

        if (routeDiscoveryService == null || routingTable == null
                || routeProbeService == null || sessionCoordinator == null
                || messagingService == null || directConnectionAttempt == null) {
            throw new IllegalArgumentException("Dependencies must not be null");
        }

        this.routeDiscoveryService = routeDiscoveryService;
        this.routingTable = routingTable;
        this.routeProbeService = routeProbeService;
        this.sessionCoordinator = sessionCoordinator;
        this.messagingService = messagingService;
        this.directConnectionAttempt = directConnectionAttempt;
    }

    public void start() {
        if (closed) throw new IllegalStateException("Chat service is closed");
        if (started.compareAndSet(false, true)) {
            outbox.scheduleWithFixedDelay(this::processOutbox, 0, 1, TimeUnit.SECONDS);
        }
    }

    public CompletableFuture<Void> prepareConversation(String destinationId) {
        return prepareConversation(destinationId, false);
    }

    private CompletableFuture<Void> prepareConversation(String destinationId, boolean refreshSession) {
        validateNodeId(destinationId);
        if (closed) return CompletableFuture.failedFuture(
                new IllegalStateException("Chat service is closed"));

        CompletableFuture<Void> preparation = new CompletableFuture<>();
        CompletableFuture<Void> existing = pendingPreparations.putIfAbsent(
                destinationId,
                preparation);

        if (existing != null) {
            return existing;
        }

        ensureRoute(destinationId)
                .thenCompose(route -> {
                    if (!refreshSession && sessionCoordinator.findSession(destinationId).isPresent()) {
                        return CompletableFuture.completedFuture(null);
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
                        preparation.complete(null);
                    } else {
                        preparation.completeExceptionally(unwrap(error));
                    }
                });

        return preparation;
    }

    public CompletableFuture<String> sendMessage(
            String destinationId,
            String text) {

        validateNodeId(destinationId);

        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Message must not be empty");
        }

        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("Chat service is closed"));
        }

        return CompletableFuture.supplyAsync(() -> {
            try {
                return messagingService.enqueueMessage(destinationId, text);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        });
    }

    private void processOutbox() {
        if (closed) return;

        Message message = null;
        try {
            long now = System.currentTimeMillis();
            message = messagingService.findNextPending(now).orElse(null);
            if (message == null || !messagingService.reserveAttempt(
                    message.messageId(), now, now + 60_000)) {
                return;
            }

            prepareConversation(message.destinationId(), message.encryptedPayload().length > 0)
                    .get(45, TimeUnit.SECONDS);

            if (!closed && !Thread.currentThread().isInterrupted()) {
                messagingService.sendQueuedMessage(message);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (Exception exception) {
            if (message != null && !closed) {
                try {
                    messagingService.deferAttempt(message.messageId(),
                            System.currentTimeMillis() + 15_000);
                } catch (Exception storageError) {
                    System.err.println("[spark] Outbox storage error: " + storageError.getMessage());
                }
            } else if (!closed) {
                System.err.println("[spark] Outbox error: " + exception.getMessage());
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        outbox.shutdownNow();
    }

    public Optional<Route> findRoute(String destinationId) {
        validateNodeId(destinationId);
        return routingTable.findRoute(destinationId);
    }

    public boolean hasSecureSession(String destinationId) {
        validateNodeId(destinationId);
        return sessionCoordinator.findSession(destinationId).isPresent();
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

    public Runnable subscribeConversations(Runnable listener) {
        return messagingService.subscribeConversations(listener);
    }

    public void setMessageHandler(Consumer<ReceivedMessage> handler) {
        messagingService.setMessageHandler(handler);
    }

    public void setDeliveryHandler(Consumer<String> handler) {
        messagingService.setDeliveryHandler(handler);
    }

    private CompletableFuture<Route> ensureRoute(String destinationId) {
        return directConnectionAttempt.apply(destinationId)
                .handle((connected, error) ->
                        routeDiscoveryService.findDirectRoute(destinationId).orElse(null))
                .thenCompose(directRoute -> {
                    if (directRoute != null) {
                        return CompletableFuture.completedFuture(directRoute);
                    }

                    return ensureRoutedRoute(destinationId);
                });
    }

    private CompletableFuture<Route> ensureRoutedRoute(String destinationId) {
        Optional<Route> currentRoute = routingTable.findRoute(destinationId);

        if (currentRoute.isEmpty()) {
            return routeDiscoveryService.discoverRouteAsync(destinationId);
        }

        try {
            return routeProbeService.probeRoute(destinationId)
                    .handle((reachable, error) -> {
                        if (error == null && Boolean.TRUE.equals(reachable)) {
                            return CompletableFuture.completedFuture(
                                    routingTable.findRoute(destinationId).orElse(currentRoute.get()));
                        }

                        routingTable.removeRoute(destinationId);
                        return routeDiscoveryService.discoverRouteAsync(destinationId);
                    })
                    .thenCompose(future -> future);
        } catch (IOException | RuntimeException exception) {
            routingTable.removeRoute(destinationId);
            return routeDiscoveryService.discoverRouteAsync(destinationId);
        }
    }

    private void validateNodeId(String nodeId) {
        if (nodeId == null || !NODE_ID_PATTERN.matcher(nodeId).matches()) {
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
