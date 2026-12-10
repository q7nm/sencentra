package io.github.q7nm.sencentra.app;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import io.github.q7nm.sencentra.concurrent.ShutdownWait;

final class BoundedTasks implements AutoCloseable {

    private final ThreadPoolExecutor executor;
    private final Set<CompletableFuture<?>> pending = new HashSet<>();
    private boolean closed;

    BoundedTasks(String name, int workers, int capacity) {
        executor = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity), task -> ShutdownWait.newWorker(task, name));
    }

    synchronized <T> CompletableFuture<T> submit(Callable<T> action) {
        Objects.requireNonNull(action);
        var result = new CompletableFuture<T>();
        if (closed) {
            result.completeExceptionally(new RejectedExecutionException("Task queue closed"));
            return result;
        }
        pending.add(result);
        try {
            executor.execute(() -> {
                Runnable complete;
                try {
                    if (result.isDone() || Thread.currentThread().isInterrupted())
                        throw new CancellationException();
                    T value = action.call();
                    complete = () -> result.complete(value);
                } catch (Throwable e) {
                    complete = () -> result.completeExceptionally(e);
                }
                synchronized (this) {
                    if (!pending.remove(result))
                        return;
                }
                complete.run();
            });
        } catch (RejectedExecutionException e) {
            pending.remove(result);
            result.completeExceptionally(e);
        }
        return result;
    }

    @Override
    public void close() {
        List<CompletableFuture<?>> abandoned;
        synchronized (this) {
            if (closed)
                return;
            closed = true;
            executor.shutdownNow();
            abandoned = List.copyOf(pending);
            pending.clear();
        }
        abandoned.forEach(future -> future.completeExceptionally(new CancellationException("Task queue closed")));
    }

    boolean awaitTermination(long millis) throws InterruptedException {
        return executor.awaitTermination(millis, TimeUnit.MILLISECONDS);
    }
}
