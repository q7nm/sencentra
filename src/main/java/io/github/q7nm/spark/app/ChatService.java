package io.github.q7nm.spark.app;

import io.github.q7nm.spark.messaging.MessagingService;
import io.github.q7nm.spark.messaging.ReceivedMessage;
import io.github.q7nm.spark.messaging.ConversationMessage;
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
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

public final class ChatService {

    private static final Pattern NODE_ID_PATTERN = Pattern.compile("[0-9a-f]{64}");

    private final RouteDiscoveryService routeDiscoveryService;
    private final RoutingTable routingTable;
    private final RouteProbeService routeProbeService;
    private final E2ESessionCoordinator sessionCoordinator;
    private final MessagingService messagingService;
    private final Function<String, CompletableFuture<Boolean>> directConnectionAttempt;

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

    public CompletableFuture<Void> prepareConversation(String destinationId) {
        validateNodeId(destinationId);

        CompletableFuture<Void> preparation = new CompletableFuture<>();
        CompletableFuture<Void> existing = pendingPreparations.putIfAbsent(
                destinationId,
                preparation);

        if (existing != null) {
            return existing;
        }

        ensureRoute(destinationId)
                .thenCompose(route -> {
                    if (sessionCoordinator.findSession(destinationId).isPresent()) {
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

        return prepareConversation(destinationId).thenApplyAsync(ignored -> {
            try {
                return messagingService.sendMessage(destinationId, text);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        });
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
