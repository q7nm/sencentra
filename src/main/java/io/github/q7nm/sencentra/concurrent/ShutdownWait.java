package io.github.q7nm.sencentra.concurrent;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class ShutdownWait {

    private static final System.Logger LOG = System.getLogger(ShutdownWait.class.getName());
    private static final long SLOW_SHUTDOWN_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final ThreadLocal<Boolean> CORE_WORKER = new ThreadLocal<>();

    private ShutdownWait() {
    }

    public static Thread newWorker(Runnable task, String name) {
        Thread thread = new Thread(() -> {
            CORE_WORKER.set(true);
            try {
                task.run();
            } finally {
                CORE_WORKER.remove();
            }
        }, name);
        thread.setDaemon(true);
        return thread;
    }

    public static void requireExternalThread() {
        if (Boolean.TRUE.equals(CORE_WORKER.get()))
            throw new IllegalStateException("Core worker cannot perform synchronous shutdown");
    }

    public static final class Once {

        private final CountDownLatch finished = new CountDownLatch(1);
        private boolean started;
        private Thread owner;
        private Throwable failure;

        public void run(Runnable action) {
            boolean first;
            synchronized (this) {
                if (owner == Thread.currentThread())
                    throw new IllegalStateException("Recursive shutdown");
                first = !started;
                if (first) {
                    started = true;
                    owner = Thread.currentThread();
                }
            }
            if (!first) {
                finish("concurrent shutdown", millis -> finished.await(millis, TimeUnit.MILLISECONDS));
                if (failure != null)
                    throw new IllegalStateException("Shutdown failed", failure);
                return;
            }
            try {
                action.run();
            } catch (RuntimeException | Error error) {
                failure = error;
                throw error;
            } finally {
                synchronized (this) {
                    owner = null;
                }
                finished.countDown();
            }
        }
    }

    public static void stopAll(Runnable... actions) {
        Throwable failure = null;
        for (Runnable action : actions) {
            try {
                action.run();
            } catch (RuntimeException | Error error) {
                if (failure == null)
                    failure = error;
                else if (failure != error)
                    failure.addSuppressed(error);
            }
        }
        if (failure instanceof RuntimeException error)
            throw error;
        if (failure instanceof Error error)
            throw error;
    }

    @FunctionalInterface
    public interface Awaiter {

        boolean awaitTermination(long millis) throws InterruptedException;
    }

    private record NamedAwaiter(String name, Awaiter delegate) implements Awaiter {

        @Override
        public boolean awaitTermination(long millis) throws InterruptedException {
            return delegate.awaitTermination(millis);
        }
    }

    public static Awaiter named(String name, Awaiter worker) {
        return new NamedAwaiter(name, worker);
    }

    public static Awaiter executor(ExecutorService executor) {
        return millis -> executor.awaitTermination(millis, TimeUnit.MILLISECONDS);
    }

    private static long remainingMillis(long deadline) {
        return Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
    }

    public static boolean awaitAll(long millis, Awaiter... workers) throws InterruptedException {
        return awaitAll(millis, _ -> {
        }, workers);
    }

    private static boolean awaitAll(long millis, Consumer<Awaiter> pending, Awaiter... workers)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        boolean terminated = true;
        for (Awaiter worker : workers) {
            if (!worker.awaitTermination(remainingMillis(deadline))) {
                terminated = false;
                pending.accept(worker);
            }
        }
        return terminated;
    }

    public static void finish(String description, Awaiter... workers) {
        boolean interrupted = Thread.interrupted();
        long start = System.nanoTime();
        boolean reported = false;
        var pending = new ArrayList<String>();
        Consumer<Awaiter> rememberPending = worker -> {
            if (worker instanceof NamedAwaiter named)
                pending.add(named.name());
        };
        try {
            for (;;) {
                pending.clear();
                try {
                    if (awaitAll(1000, rememberPending, workers))
                        return;
                } catch (InterruptedException exception) {
                    interrupted = true;
                }
                if (!reported && System.nanoTime() - start >= SLOW_SHUTDOWN_NANOS) {
                    String remaining = pending.isEmpty() ? "" : " (pending: " + String.join(", ", pending) + ")";
                    LOG.log(System.Logger.Level.WARNING,
                            "Still waiting for " + description + " to stop after 5 s" + remaining);
                    reported = true;
                }
            }
        } catch (RuntimeException error) {
            throw new IllegalStateException("Cannot wait for " + description + " to stop", error);
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }
}
