package io.github.q7nm.sencentra.files.transfer;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import io.github.q7nm.sencentra.files.transit.FileRouteRefusal;
import io.github.q7nm.sencentra.routing.Route;

final class FileRoutePlanner {

    private static final int MAX_TRANSFERS = 1024;
    private static final int MAX_NODES = 32;
    private static final int MAX_PATHS = 8;
    private static final long IDLE = TimeUnit.MINUTES.toNanos(10);
    private final Map<String, State> states = new HashMap<>();
    private final LongSupplier clock;

    record Exclusions(List<String> nodes, List<List<String>> paths, List<List<String>> retryablePaths) {
    }

    private static final class State {

        final Map<String, Long> nodes = new LinkedHashMap<>();
        final Map<List<String>, Long> paths = new LinkedHashMap<>();
        final Map<List<String>, Long> transientPaths = new LinkedHashMap<>();
        List<Route> candidates = List.of();
        long verifiedUntil;
        long touched;
    }

    FileRoutePlanner() {
        this(System::nanoTime);
    }

    FileRoutePlanner(LongSupplier clock) {
        this.clock = clock;
    }

    private State state(String id, long now) {
        State existing = states.get(id);
        if (existing == null) {
            if (states.size() >= MAX_TRANSFERS) {
                states.values().removeIf(s -> now - s.touched >= IDLE);
                if (states.size() >= MAX_TRANSFERS)
                    return null;
            }
            existing = new State();
            states.put(id, existing);
        }
        existing.touched = now;
        existing.nodes.values().removeIf(until -> now - until >= 0);
        existing.paths.values().removeIf(until -> now - until >= 0);
        existing.transientPaths.values().removeIf(until -> now - until >= 0);
        return existing;
    }

    synchronized Route select(String id) {
        long now = clock.getAsLong();
        State state = state(id, now);
        if (state == null || state.candidates.isEmpty() || now - state.verifiedUntil >= 0)
            return null;
        return state.candidates.stream()
                .filter(route -> !route.isExpired() && !state.paths.containsKey(route.path())
                        && !state.transientPaths.containsKey(route.path())
                        && route.path().stream().noneMatch(state.nodes::containsKey))
                .findFirst().orElse(null);
    }

    synchronized void update(String id, List<Route> routes) {
        long now = clock.getAsLong();
        State state = state(id, now);
        if (state == null)
            return;
        state.candidates = routes.stream().limit(4).toList();
        for (Route route : state.candidates)
            state.transientPaths.remove(route.path());
        state.verifiedUntil = now + TimeUnit.SECONDS.toNanos(10);
    }

    synchronized Exclusions exclusions(String id) {
        State state = state(id, clock.getAsLong());
        return state == null ? null
                : new Exclusions(List.copyOf(state.nodes.keySet()),
                        Stream.concat(state.paths.keySet().stream(), state.transientPaths.keySet().stream()).distinct()
                                .toList(),
                        state.transientPaths.keySet().stream().filter(path -> !state.paths.containsKey(path)).toList());
    }

    synchronized void failed(String id, List<String> path) {
        long now = clock.getAsLong();
        State state = state(id, now);
        if (state == null)
            return;
        cool(state.transientPaths, List.copyOf(path), now + TimeUnit.SECONDS.toNanos(20), MAX_PATHS);
    }

    synchronized void refused(String id, String relay, FileRouteRefusal.Reason reason, List<String> path) {
        long now = clock.getAsLong();
        State state = state(id, now);
        if (state == null)
            return;
        if (reason == FileRouteRefusal.Reason.UNREACHABLE) {
            failed(id, path);
            return;
        }
        if (reason == FileRouteRefusal.Reason.RATE) {
            boolean alternative = now - state.verifiedUntil < 0 && state.candidates.stream()
                    .anyMatch(route -> !route.isExpired() && !route.path().contains(relay)
                            && !state.paths.containsKey(route.path()) && !state.transientPaths.containsKey(route.path())
                            && route.path().stream().noneMatch(state.nodes::containsKey));
            if (!alternative)
                return;
        }
        long until = now + TimeUnit.SECONDS.toNanos(reason == FileRouteRefusal.Reason.RATE ? 5 : 30);
        cool(state.nodes, relay, until, MAX_NODES);
        cool(state.paths, List.copyOf(path), until, MAX_PATHS);
    }

    private static <K> void cool(Map<K, Long> map, K key, long until, int limit) {
        if (!map.containsKey(key) && map.size() >= limit) {
            var earliest = map.entrySet().stream().min(Map.Entry.comparingByValue()).orElseThrow();
            map.remove(earliest.getKey());
        }
        map.merge(key, until, (left, right) -> Math.max(Objects.requireNonNull(left), Objects.requireNonNull(right)));
    }

    synchronized void complete(String id) {
        states.remove(id);
    }
}
