package io.github.q7nm.sencentra.app;

import io.github.q7nm.sencentra.messaging.model.Message;
import java.sql.SQLException;
import java.util.Optional;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Dispatches persisted, due messages without waiting for another recipient's
 * network work.
 */
final class RecipientOutbox implements AutoCloseable {
    @FunctionalInterface
    interface Pending {
        Optional<Message> next(Set<String> excludedRecipients) throws SQLException;
    }

    private final int limit;
    private final ExecutorService workers;
    private final Set<String> active = ConcurrentHashMap.newKeySet();
    private boolean closed;
    private Set<String> direct = Set.of(), reachable = Set.of();
    private final Set<String> wakePending = new HashSet<>();

    @FunctionalInterface
    interface Wake {
        void reset(Set<String> recipients) throws SQLException;
    }

    synchronized void refreshReachability(Set<String> connected, Set<String> routed, Wake wake) throws SQLException {
        if (closed)
            return;
        Set<String> available = new HashSet<>(routed);
        available.addAll(connected);
        wakePending.retainAll(available);
        for (String peer : available)
            if (!reachable.contains(peer))
                wakePending.add(peer);
        for (String peer : connected)
            if (!direct.contains(peer))
                wakePending.add(peer);
        reachable = Set.copyOf(available);
        direct = Set.copyOf(connected);
        Set<String> ready = new HashSet<>(wakePending);
        ready.removeAll(active);
        if (!ready.isEmpty()) {
            wake.reset(Set.copyOf(ready));
            wakePending.removeAll(ready);
        }
    }

    RecipientOutbox(int limit) {
        if (limit < 1)
            throw new IllegalArgumentException("Invalid outbox limit");
        this.limit = limit;
        workers = Executors.newFixedThreadPool(limit, task -> {
            Thread thread = new Thread(task, "sencentra-outbox-delivery");
            thread.setDaemon(true);
            return thread;
        });
    }

    synchronized void dispatch(Pending pending, Consumer<Message> delivery) throws SQLException {
        if (closed)
            return;
        int available = limit - active.size();
        for (int i = 0; i < available; i++) {
            var message = pending.next(Set.copyOf(active)).orElse(null);
            if (message == null)
                return;
            String recipient = message.destinationId();
            if (!active.add(recipient))
                return;
            try {
                workers.execute(() -> {
                    try {
                        delivery.accept(message);
                    } finally {
                        active.remove(recipient);
                    }
                });
            } catch (RejectedExecutionException e) {
                active.remove(recipient);
                if (!closed)
                    throw e;
                return;
            }
        }
    }

    @Override
    public synchronized void close() {
        if (closed)
            return;
        closed = true;
        workers.shutdownNow();
    }

    boolean awaitTermination(long millis) throws InterruptedException {
        return workers.awaitTermination(millis, TimeUnit.MILLISECONDS);
    }
}
