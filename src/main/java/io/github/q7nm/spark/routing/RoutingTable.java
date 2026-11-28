package io.github.q7nm.spark.routing;

import io.github.q7nm.spark.config.NetworkLimits;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public class RoutingTable {

    private final String localNodeId;

    private final ConcurrentMap<String, Route> routes = new ConcurrentHashMap<>();
    private volatile Runnable changeHandler = () -> {};

    public void setChangeHandler(Runnable handler) {
        this.changeHandler = java.util.Objects.requireNonNull(handler);
    }

    public RoutingTable(String localNodeId) {
        if (localNodeId == null || localNodeId.isBlank()) {
            throw new IllegalArgumentException("Local node ID must not be empty");
        }

        this.localNodeId = localNodeId;
    }

    public synchronized boolean addRoute(Route route) {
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

        if (!routes.containsKey(route.destinationId())
                && routes.size() >= NetworkLimits.MAX_ROUTES) {
            removeExpiredRoutes();
            if (routes.size() >= NetworkLimits.MAX_ROUTES) return false;
        }

        boolean updated = routes.compute(route.destinationId(), (destination, existing) -> {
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
        if (updated) changeHandler.run();
        return updated;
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
            if (routes.remove(destinationId, route)) changeHandler.run();
            return Optional.empty();
        }

        return Optional.of(route);
    }

    public boolean removeRoute(String destinationId) {
        if (destinationId == null || destinationId.isBlank()) {
            return false;
        }

        boolean removed = routes.remove(destinationId) != null;
        if (removed) changeHandler.run();
        return removed;
    }

    public void removeRoutesThrough(String peerId) {
        if (peerId == null || peerId.isBlank()) {
            return;
        }

        if (routes.entrySet().removeIf(entry -> entry.getValue().nextHopId().equals(peerId))) {
            changeHandler.run();
        }
    }

    public void removeExpiredRoutes() {
        if (routes.entrySet().removeIf(entry -> entry.getValue().isExpired())) {
            changeHandler.run();
        }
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
        if (!routes.isEmpty()) {
            routes.clear();
            changeHandler.run();
        }
    }
}