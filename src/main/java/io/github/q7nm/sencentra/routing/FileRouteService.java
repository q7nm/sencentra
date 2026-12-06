package io.github.q7nm.sencentra.routing;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.RouteRequirements;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public final class FileRouteService {

    private final RoutingTable routingTable;
    private final RouteDiscoveryService discovery;
    private final RouteProbeService probes;

    public FileRouteService(RoutingTable routingTable, RouteDiscoveryService discovery,
            RouteProbeService probes) {
        this.routingTable = routingTable;
        this.discovery = discovery;
        this.probes = probes;
    }

    public CompletableFuture<List<Route>> findRoutes(String destinationId, long fileBytes,
            List<String> excludedNodes) {
        return findRoutes(destinationId, fileBytes, excludedNodes, List.of());
    }

    public CompletableFuture<List<Route>> findRoutes(String destinationId, long fileBytes,
            List<String> excludedNodes, List<List<String>> excludedPaths) {
        return findRoutes(destinationId, fileBytes, excludedNodes, excludedPaths, List.of());
    }

    public CompletableFuture<List<Route>> findRoutes(String destinationId, long fileBytes,
            List<String> excludedNodes, List<List<String>> excludedPaths, List<List<String>> retryablePaths) {
        List<List<String>> cooledPaths = excludedPaths.stream().map(List::copyOf).toList();
        List<List<String>> retryable = retryablePaths.stream().map(List::copyOf).filter(cooledPaths::contains).toList();
        RouteRequirements requirements = new RouteRequirements(fileBytes, excludedNodes);
        if (!requirements.requiresFileRelay()) {
            throw new IllegalArgumentException("File size must be positive");
        }
        if (destinationId == null || !NodeIdentity.isCanonicalId(destinationId)
                || requirements.excludedNodes().contains(destinationId)) {
            throw new IllegalArgumentException("Invalid destination");
        }

        return verify(routingTable.findRoutes(destinationId), requirements, cooledPaths)
                .thenCompose(cached -> {
                    if (!cached.isEmpty())
                        return CompletableFuture.completedFuture(cached);
                    var discovered = discovery.discoverCandidatesAsync(destinationId, requirements);
                    if (retryable.isEmpty())
                        return discovered.thenCompose(candidates -> verify(candidates, requirements, cooledPaths));
                    return discovered.exceptionally(error -> List.of())
                            .thenCompose(candidates -> verify(candidates, requirements, cooledPaths)
                                    .thenCompose(alternatives -> {
                                        if (!alternatives.isEmpty())
                                            return CompletableFuture.completedFuture(alternatives);
                                        var previous = new ArrayList<Route>();
                                        previous.addAll(candidates);
                                        for (Route route : routingTable.findRoutes(destinationId)) {
                                            if (previous.stream()
                                                    .noneMatch(candidate -> candidate.path().equals(route.path())))
                                                previous.add(route);
                                        }
                                        return verify(
                                                previous.stream().filter(route -> retryable.contains(route.path()))
                                                        .toList(),
                                                requirements, List.of());
                                    }));
                })
                .thenCompose(routes -> routes.isEmpty()
                        ? CompletableFuture.failedFuture(new IOException("No permitted file route found"))
                        : CompletableFuture.completedFuture(routes));
    }

    private CompletableFuture<List<Route>> verify(List<Route> routes,
            RouteRequirements requirements, List<List<String>> cooledPaths) {
        List<Route> candidates = routes.stream()
                .filter(route -> !route.isExpired() && requirements.permitsPath(route.path())
                        && !cooledPaths.contains(route.path()))
                .toList();
        List<CompletableFuture<Boolean>> checks = candidates.stream()
                .map(route -> check(route, requirements)).toList();

        return CompletableFuture.allOf(checks.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> {
                    var accepted = new ArrayList<Route>();
                    for (int i = 0; i < candidates.size(); i++) {
                        Route route = candidates.get(i);
                        if (checks.get(i).join() && !route.isExpired())
                            accepted.add(route);
                    }
                    return routingTable.rank(accepted).stream().limit(4).toList();
                });
    }

    private CompletableFuture<Boolean> check(Route route, RouteRequirements requirements) {
        try {
            return probes.probeRoute(route, requirements)
                    .handle((ok, error) -> error == null && Boolean.TRUE.equals(ok));
        } catch (IOException | RuntimeException exception) {
            return CompletableFuture.completedFuture(false);
        }
    }
}
