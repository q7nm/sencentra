package io.github.q7nm.sencentra.concurrent;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

public final class ShutdownWait {
    private static final long GRACE_MILLIS = 5000;

    private ShutdownWait() {}

    @FunctionalInterface
    public interface Awaiter {
        boolean awaitTermination(long millis) throws InterruptedException;
    }

    public static Awaiter executor(ExecutorService executor) {
        return millis -> executor.awaitTermination(millis, TimeUnit.MILLISECONDS);
    }

    private static long remainingMillis(long deadline) {
        return Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
    }

    public static boolean awaitAll(long millis, Awaiter... workers) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        boolean terminated = true;
        for (Awaiter worker : workers) {
            if (!worker.awaitTermination(remainingMillis(deadline))) terminated = false;
        }
        return terminated;
    }

    public static void finish(String description, Awaiter... workers) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(GRACE_MILLIS);
        boolean interrupted = Thread.interrupted();
        boolean warned = false;
        try {
            for (;;) {
                long remaining = remainingMillis(deadline);
                if (!warned && remaining == 0) {
                    System.err.println("[sencentra] Waiting for " + description + " to stop");
                    warned = true;
                }
                try {
                    if (awaitAll(warned ? 1000 : remaining, workers)) return;
                } catch (InterruptedException exception) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
