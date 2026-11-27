package io.github.q7nm.spark.routing;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public class RoutingTable {

    private final String localNodeId;

    private final ConcurrentMap<String, Route> routes = new ConcurrentHashMap<>();

    public RoutingTable(String localNodeId) {
        if (localNodeId == null || localNodeId.isBlank()) {
            throw new IllegalArgumentException("Local node ID must not be empty");
        }

        this.localNodeId = localNodeId;
    }

    public boolean addRoute(Route route) {
        if (route == null) {
            throw new IllegalArgumentException("Route must not be null");
        }

        if (route.destinationId().equals(localNodeId)) {
            return false;
        }

        if (!route.path().get(0).equals(localNodeId)) {
            throw new IllegalArgumentException("Route does not start with local node");
        }

        if (route.isExpired()) {
            return false;
        }

        return routes.compute(route.destinationId(), (destination, existing) -> {
            if (existing == null || existing.isExpired()) {
                return route;
            }

            if (route.hopCount() < existing.hopCount()) {
                return route;
            }

            if (route.hopCount() == existing.hopCount()
                    && route.createdAt() > existing.createdAt()) {
                return route;
            }

            return existing;
        }) == route;
    }

    public Optional<Route> findRoute(String destinationId) {
        if (destinationId == null || destinationId.isBlank()) {
            return Optional.empty();
        }

        Route route = routes.get(destinationId);

        if (route == null) {
            return Optional.empty();
        }

        if (route.isExpired()) {
            routes.remove(destinationId, route);
            return Optional.empty();
        }

        return Optional.of(route);
    }

    public boolean removeRoute(String destinationId) {
        if (destinationId == null || destinationId.isBlank()) {
            return false;
        }

        return routes.remove(destinationId) != null;
    }

    public void removeRoutesThrough(String peerId) {
        if (peerId == null || peerId.isBlank()) {
            return;
        }

        routes.entrySet().removeIf(entry -> entry.getValue().nextHopId().equals(peerId));
    }

    public void removeExpiredRoutes() {
        routes.entrySet().removeIf(entry -> entry.getValue().isExpired());
    }

    public List<Route> getAllRoutes() {
        removeExpiredRoutes();

        return routes.values()
                .stream()
                .sorted(Comparator.comparing(Route::destinationId))
                .toList();
    }

    public int getRouteCount() {
        removeExpiredRoutes();
        return routes.size();
    }

    public void clear() {
        routes.clear();
    }
}