package io.github.q7nm.sencentra.network.transport;

import io.github.q7nm.sencentra.peer.Neighbor;
import io.github.q7nm.sencentra.storage.directory.NeighborStorage;

import java.sql.SQLException;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

public final class ReconnectService implements AutoCloseable {

    private final NeighborStorage storage;
    private final Predicate<String> connected;
    private final Predicate<Neighbor> reconnect;
    private final ConcurrentHashMap<String, Neighbor> neighbors = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Retry> retries = new ConcurrentHashMap<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "sencentra-reconnect");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean closed;

    public ReconnectService(NeighborStorage storage, Predicate<String> connected,
            Predicate<Neighbor> reconnect) throws SQLException {
        this.storage = storage;
        this.connected = connected;
        this.reconnect = reconnect;
        for (Neighbor neighbor : storage.findAll()) {
            neighbors.put(neighbor.nodeId(), neighbor);
        }
    }

    public void start() {
        worker.scheduleWithFixedDelay(this::tick, 0, 2, TimeUnit.SECONDS);
    }

    public synchronized void remember(Neighbor neighbor) throws SQLException {
        if (closed)
            return;
        storage.save(neighbor);
        neighbors.put(neighbor.nodeId(), neighbor);
        retries.remove(neighbor.nodeId());
    }

    public synchronized void refresh(Neighbor previous, String host, int port)
            throws SQLException {
        if (isEnabled(previous) && (!previous.host().equals(host) || previous.port() != port)) {
            remember(new Neighbor(previous.nodeId(), host, port));
        }
    }

    public synchronized void forget(String nodeId) throws SQLException {
        storage.remove(nodeId);
        neighbors.remove(nodeId);
        retries.remove(nodeId);
    }

    public Optional<Neighbor> find(String nodeId) {
        return Optional.ofNullable(neighbors.get(nodeId));
    }

    public boolean isEnabled(Neighbor neighbor) {
        return !closed && neighbor.equals(neighbors.get(neighbor.nodeId()));
    }

    public List<Neighbor> getNeighbors() {
        return neighbors.values().stream()
                .sorted(Comparator.comparing((Neighbor nonnullValue) -> Objects.requireNonNull(nonnullValue).nodeId()))
                .toList();
    }

    private void tick() {
        if (closed)
            return;
        try {
            long now = System.nanoTime();
            for (Neighbor neighbor : getNeighbors()) {
                String id = neighbor.nodeId();
                if (connected.test(id)) {
                    retries.remove(id);
                }
            }

            Neighbor target = getNeighbors().stream()
                    .filter(neighbor -> !connected.test(neighbor.nodeId()))
                    .filter(neighbor -> {
                        Retry retry = retries.get(neighbor.nodeId());
                        return retry == null || retry.nextAttempt() <= now;
                    })
                    .min(Comparator.comparingLong(neighbor -> {
                        Retry retry = retries.get(neighbor.nodeId());
                        return retry == null ? Long.MIN_VALUE : retry.nextAttempt();
                    }))
                    .orElse(null);

            if (target == null || !isEnabled(target))
                return;

            String id = target.nodeId();
            if (reconnect.test(target) || connected.test(id)) {
                retries.remove(id);
            } else if (isEnabled(target)) {
                Retry previous = retries.get(id);
                int failures = previous == null ? 1 : Math.min(5, previous.failures() + 1);
                long seconds = Math.min(60, 5L << (failures - 1));
                retries.put(id, new Retry(failures,
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)));
            }
        } catch (RuntimeException exception) {
            if (!closed) {
                System.err.println("[sencentra] Reconnect error: " + exception.getMessage());
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        worker.shutdownNow();
    }

    public boolean awaitTermination(long millis) throws InterruptedException {
        return worker.awaitTermination(millis, TimeUnit.MILLISECONDS);
    }

    private record Retry(int failures, long nextAttempt) {
    }
}
