package io.github.q7nm.sencentra.concurrent;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class ShutdownWaitCheck {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        var calls = new AtomicInteger();
        check(!ShutdownWait.awaitAll(0,
                millis -> { calls.incrementAndGet(); return false; },
                millis -> { calls.incrementAndGet(); return true; }),
                "An unfinished worker was reported as stopped");
        check(calls.get() == 2, "A timeout skipped the next worker");

        var attempts = new AtomicInteger();
        Thread.currentThread().interrupt();
        try {
            ShutdownWait.finish("test workers", millis -> {
                check(!Thread.currentThread().isInterrupted(), "Wait entered with interrupt set");
                if (attempts.getAndIncrement() == 0) throw new InterruptedException();
                return true;
            });
            check(attempts.get() == 2, "Interrupted wait was not retried");
            check(Thread.currentThread().isInterrupted(), "Interrupt was not restored");
        } finally {
            Thread.interrupted();
        }

        var worker = Executors.newSingleThreadExecutor();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var waiting = new CountDownLatch(1);
        var finished = new AtomicBoolean();
        var interrupted = new AtomicBoolean();
        var failure = new AtomicReference<Throwable>();
        var waiter = new Thread(() -> {
            try {
                ShutdownWait.finish("test executor", millis -> {
                    waiting.countDown();
                    return worker.awaitTermination(millis, TimeUnit.MILLISECONDS);
                });
                check(worker.isTerminated(), "Cleanup preceded worker termination");
                interrupted.set(Thread.currentThread().isInterrupted());
                finished.set(true);
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        waiter.setDaemon(true);
        try {
            worker.submit(() -> {
                entered.countDown();
                release.await();
                return null;
            });
            check(entered.await(2, TimeUnit.SECONDS), "Worker did not start");
            worker.shutdown();
            waiter.start();
            check(waiting.await(2, TimeUnit.SECONDS), "Shutdown wait did not start");
            waiter.interrupt();
            check(!finished.get(), "Shutdown returned before active work finished");
        } finally {
            release.countDown();
            worker.shutdown();
            waiter.join(3000);
        }
        check(failure.get() == null, "Shutdown wait failed: " + failure.get());
        check(finished.get() && interrupted.get(), "Shutdown did not finish and restore interrupt");
        System.out.println("Sencentra shutdown deadline and interrupt checks passed");
    }
}
