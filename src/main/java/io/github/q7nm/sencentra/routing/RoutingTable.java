package io.github.q7nm.sencentra.routing;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;

public class RoutingTable {

    private static final Comparator<Route> TIE_BREAKER = Comparator
            .comparingInt((Route nonnullValue) -> Objects.requireNonNull(nonnullValue).hopCount())
            .thenComparing(route -> String.join(":", route.path()));

    private final NetworkStatistics statistics;

    private final String localNodeId;
    private final Map<String, List<Route>> routes = new HashMap<>();
    private int routeCount;
    private volatile Runnable changeHandler = () -> {
    };
    private volatile Predicate<List<String>> pathAllowed = path -> true;

    public synchronized void setPathPolicy(Predicate<List<String>> policy) {
        pathAllowed = Objects.requireNonNull(policy);
        removeExpiredRoutes();
    }

    public RoutingTable(String localNodeId, NetworkStatistics statistics) {
        if (localNodeId == null || localNodeId.isBlank()) {
            throw new IllegalArgumentException("Local node ID must not be empty");
        }
        this.localNodeId = localNodeId;
        this.statistics = Objects.requireNonNull(statistics);
    }

    public void setChangeHandler(Runnable handler) {
        this.changeHandler = Objects.requireNonNull(handler);
    }

    public synchronized boolean addRoute(Route route) {
        Objects.requireNonNull(route);
        if (!localNodeId.equals(route.path().getFirst())) {
            throw new IllegalArgumentException("Route does not start with local node");
        }
        if (localNodeId.equals(route.destinationId()) || route.isExpired() || !pathAllowed.test(route.path()))
            return false;

        if (routeCount >= NetworkLimits.MAX_ROUTES)
            removeExpiredRoutes();
        else
            pruneDestination(route.destinationId());
        List<Route> old = routes.getOrDefault(route.destinationId(), List.of());
        Route existing = old.stream().filter(r -> r.path().equals(route.path())).findFirst().orElse(null);
        if (existing != null && existing.expiresAt() >= route.expiresAt())
            return false;
        if (existing == null && routeCount >= NetworkLimits.MAX_ROUTES
                && old.size() < NetworkLimits.MAX_ROUTES_PER_DESTINATION)
            return false;

        List<Route> candidates = new ArrayList<>(old);
        candidates.removeIf(r -> r.path().equals(route.path()));
        candidates.add(route);
        candidates = new ArrayList<>(rank(candidates));

        List<Route> selected = new ArrayList<>();
        Set<String> firstHops = new HashSet<>();
        for (Route candidate : candidates) {
            if (selected.size() == NetworkLimits.MAX_ROUTES_PER_DESTINATION)
                break;
            if (firstHops.add(candidate.nextHopId()))
                selected.add(candidate);
        }
        for (Route candidate : candidates) {
            if (selected.size() == NetworkLimits.MAX_ROUTES_PER_DESTINATION)
                break;
            if (!selected.contains(candidate))
                selected.add(candidate);
        }
        selected = rank(selected);
        if (!selected.contains(route))
            return false;
        replace(route.destinationId(), selected);
        changeHandler.run();
        return true;
    }

    public synchronized Optional<Route> findRoute(String destinationId) {
        return findRoutes(destinationId).stream().findFirst();
    }

    public synchronized List<Route> findRoutes(String destinationId) {
        if (destinationId == null || destinationId.isBlank())
            return List.of();
        pruneDestination(destinationId);
        return rank(routes.getOrDefault(destinationId, List.of()));
    }

    public synchronized boolean removeRoute(Route route) {
        Objects.requireNonNull(route);
        List<Route> old = routes.get(route.destinationId());
        if (old == null || !old.contains(route))
            return false;
        replace(route.destinationId(), old.stream().filter(r -> !r.equals(route)).toList());
        changeHandler.run();
        return true;
    }

    public synchronized boolean removeRoute(String destinationId) {
        List<Route> removed = routes.remove(destinationId);
        if (removed == null)
            return false;
        routeCount -= removed.size();
        changeHandler.run();
        return true;
    }

    public synchronized void removeRoutesThrough(String peerId) {
        if (peerId == null || peerId.isBlank())
            return;
        boolean changed = false;
        for (String destination : List.copyOf(routes.keySet())) {
            List<Route> old = routes.get(destination);
            List<Route> kept = old.stream().filter(r -> !peerId.equals(r.nextHopId())).toList();
            if (kept.size() != old.size()) {
                replace(destination, kept);
                changed = true;
            }
        }
        if (changed)
            changeHandler.run();
    }

    public synchronized void removeExpiredRoutes() {
        boolean changed = false;
        for (String destination : List.copyOf(routes.keySet())) {
            List<Route> old = routes.get(destination);
            List<Route> kept = old.stream().filter(r -> !r.isExpired() && pathAllowed.test(r.path())).toList();
            if (kept.size() != old.size()) {
                replace(destination, kept);
                changed = true;
            }
        }
        if (changed)
            changeHandler.run();
    }

    private void pruneDestination(String destinationId) {
        List<Route> old = routes.get(destinationId);
        if (old == null)
            return;
        List<Route> kept = old.stream().filter(r -> !r.isExpired() && pathAllowed.test(r.path())).toList();
        if (kept.size() != old.size()) {
            replace(destinationId, kept);
            changeHandler.run();
        }
    }

    private void replace(String destinationId, List<Route> replacement) {
        List<Route> old = routes.getOrDefault(destinationId, List.of());
        routeCount += replacement.size() - old.size();
        if (replacement.isEmpty())
            routes.remove(destinationId);
        else
            routes.put(destinationId, List.copyOf(replacement));
    }

    public synchronized Set<String> reachableDestinations(Set<String> connected) {
        long now = System.currentTimeMillis();
        Set<String> available = new HashSet<>();
        routes.forEach((destination, candidates) -> {
            if (candidates.stream().anyMatch(route -> route.expiresAt() > now && connected.contains(route.nextHopId())
                    && pathAllowed.test(route.path())))
                available.add(destination);
        });
        return Set.copyOf(available);
    }

    public synchronized List<Route> getAllRoutes() {
        removeExpiredRoutes();
        return routes.keySet().stream().sorted().flatMap(destination -> rank(routes.get(destination)).stream())
                .toList();
    }

    public double score(Route route) {
        return RouteQuality.score(route, statistics.findRouteMetrics(route.path()).orElse(null),
                System.currentTimeMillis());
    }

    public List<Route> rank(List<Route> candidates) {
        long now = System.currentTimeMillis();
        return candidates.stream()
                .map(route -> new RankedRoute(route,
                        RouteQuality.score(route, statistics.findRouteMetrics(route.path()).orElse(null), now)))
                .sorted(Comparator
                        .comparingDouble((RankedRoute nonnullValue) -> Objects.requireNonNull(nonnullValue).score())
                        .thenComparing(nonnullValue -> Objects.requireNonNull(nonnullValue).route(), TIE_BREAKER))
                .map(nonnullValue -> Objects.requireNonNull(nonnullValue).route()).toList();
    }

    public void notifyQualityChanged() {
        changeHandler.run();
    }

    private record RankedRoute(Route route, double score) {
    }

    public synchronized int getRouteCount() {
        removeExpiredRoutes();
        return routeCount;
    }

    public synchronized void clear() {
        if (routes.isEmpty())
            return;
        routes.clear();
        routeCount = 0;
        changeHandler.run();
    }
}
