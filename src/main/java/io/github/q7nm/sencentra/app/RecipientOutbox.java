package io.github.q7nm.sencentra.app;

import java.sql.SQLException;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import io.github.q7nm.sencentra.concurrent.ShutdownWait;
import io.github.q7nm.sencentra.messaging.model.Message;

final class RecipientOutbox implements AutoCloseable {

    @FunctionalInterface
    interface Pending {

        Optional<Message> next(Set<String> excludedRecipients) throws SQLException;
    }

    @FunctionalInterface
    interface Delivery {

        CompletionStage<Void> start(Message message, Executor send, Executor fallback);
    }

    private final int limit;
    private final ExecutorService workers, fallbackWorkers;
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

    RecipientOutbox(int workerCount, int limit) {
        if (workerCount < 1 || limit < workerCount)
            throw new IllegalArgumentException("Invalid outbox limit");
        this.limit = limit;
        workers = Executors.newFixedThreadPool(workerCount,
                task -> ShutdownWait.newWorker(task, "sencentra-outbox-delivery"));
        fallbackWorkers = Executors.newFixedThreadPool(workerCount,
                task -> ShutdownWait.newWorker(task, "sencentra-outbox-fallback"));
    }

    synchronized void dispatch(Pending pending, Delivery delivery) throws SQLException {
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
                        delivery.start(message, workers, fallbackWorkers)
                                .whenComplete((_, error) -> active.remove(recipient));
                    } catch (RuntimeException | Error failure) {
                        active.remove(recipient);
                        throw failure;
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
        fallbackWorkers.shutdownNow();
        active.clear();
    }

    boolean awaitTermination(long millis) throws InterruptedException {
        return ShutdownWait.awaitAll(millis, ShutdownWait.executor(workers), ShutdownWait.executor(fallbackWorkers));
    }
}
