package io.github.q7nm.sencentra.concurrent;

import io.github.q7nm.sencentra.gui.GuiWorkers;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class ShutdownWaitCheck {

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    private static void checkOnce() throws Exception {
        var once = new ShutdownWait.Once();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var waiting = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var interrupted = new AtomicBoolean();
        var failure = new AtomicReference<Throwable>();
        var first = Thread.ofPlatform().daemon().unstarted(() -> {
            try {
                once.run(() -> {
                    calls.incrementAndGet();
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException error) {
                        throw new AssertionError(error);
                    }
                });
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        var second = Thread.ofPlatform().daemon().unstarted(() -> {
            try {
                Thread.currentThread().interrupt();
                waiting.countDown();
                once.run(calls::incrementAndGet);
                interrupted.set(Thread.currentThread().isInterrupted());
            } catch (Throwable error) {
                failure.set(error);
            } finally {
                returned.countDown();
            }
        });
        try {
            first.start();
            check(entered.await(2, TimeUnit.SECONDS), "First close did not enter");
            second.start();
            check(waiting.await(2, TimeUnit.SECONDS), "Second close did not enter");
            check(!returned.await(100, TimeUnit.MILLISECONDS), "Concurrent close returned early");
        } finally {
            release.countDown();
            first.join(3000);
            second.join(3000);
        }
        check(!first.isAlive() && !second.isAlive() && failure.get() == null, "Close failed: " + failure.get());
        check(interrupted.get(), "Concurrent close lost interrupt");
        once.run(calls::incrementAndGet);
        check(calls.get() == 1, "Cleanup ran more than once");

        var failed = new ShutdownWait.Once();
        var cause = new IllegalArgumentException("cleanup failure");
        try {
            failed.run(() -> {
                throw cause;
            });
            throw new AssertionError("Cleanup failure was lost");
        } catch (IllegalArgumentException expected) {
            check(expected == cause, "Original cleanup failure was replaced");
        }
        try {
            failed.run(calls::incrementAndGet);
            throw new AssertionError("Repeated close lost cleanup failure");
        } catch (IllegalStateException expected) {
            check(expected.getCause() == cause, "Repeated close lost failure cause");
        }
        check(calls.get() == 1, "Failed cleanup was repeated");

        var recursive = new ShutdownWait.Once();
        try {
            recursive.run(() -> recursive.run(calls::incrementAndGet));
            throw new AssertionError("Recursive shutdown accepted");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().equals("Recursive shutdown"), "Unexpected recursive shutdown error");
        }
    }

    private static void checkStopAll() {
        var calls = new AtomicInteger();
        var primary = new IllegalStateException("first failure");
        var secondary = new IllegalArgumentException("second failure");
        try {
            ShutdownWait.stopAll(() -> {
                throw primary;
            }, calls::incrementAndGet, () -> {
                throw secondary;
            }, () -> {
                throw primary;
            }, calls::incrementAndGet);
            throw new AssertionError("Shutdown failure was lost");
        } catch (IllegalStateException expected) {
            check(expected == primary, "First shutdown failure was replaced");
            check(expected.getSuppressed().length == 1 && expected.getSuppressed()[0] == secondary,
                    "Independent shutdown failure was lost");
        }
        check(calls.get() == 2, "A shutdown failure skipped another stop action");
        ShutdownWait.stopAll(calls::incrementAndGet, calls::incrementAndGet);
        check(calls.get() == 4, "Successful shutdown actions were skipped");
    }

    private static void checkGuiSelfClose() throws Exception {
        try (var workers = new GuiWorkers()) {
            var rejected = workers.commands().submit(() -> {
                try {
                    workers.close();
                    return false;
                } catch (IllegalStateException expected) {
                    return true;
                }
            });
            check(Boolean.TRUE.equals(rejected.get(5, TimeUnit.SECONDS)), "GUI worker accepted self-close");
            var next = workers.commands().submit(() -> 42);
            check(Integer.valueOf(42).equals(next.get(5, TimeUnit.SECONDS)), "Rejected self-close stopped GUI lane");
        }
    }

    public static void main(String[] args) throws Exception {
        checkGuiSelfClose();
        checkStopAll();
        checkOnce();
        var calls = new AtomicInteger();
        check(!ShutdownWait.awaitAll(0,
                millis -> {
                    calls.incrementAndGet();
                    return false;
                },
                millis -> {
                    calls.incrementAndGet();
                    return true;
                }),
                "An unfinished worker was reported as stopped");
        check(calls.get() == 2, "A timeout skipped the next worker");

        var attempts = new AtomicInteger();
        Thread.currentThread().interrupt();
        try {
            ShutdownWait.finish("test workers", millis -> {
                check(!Thread.currentThread().isInterrupted(), "Wait entered with interrupt set");
                if (attempts.getAndIncrement() == 0)
                    throw new InterruptedException();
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
