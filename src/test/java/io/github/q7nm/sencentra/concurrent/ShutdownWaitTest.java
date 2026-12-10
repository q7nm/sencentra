package io.github.q7nm.sencentra.concurrent;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.q7nm.sencentra.gui.GuiWorkers;

@Tag("component")
@Tag("core-hardening")
@Timeout(180)
final class ShutdownWaitTest {

    @Test
    void oneShutdownSharesTheSameOutcome() throws Exception {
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
            assertTrue(entered.await(2, TimeUnit.SECONDS), "First close did not enter");
            second.start();
            assertTrue(waiting.await(2, TimeUnit.SECONDS), "Second close did not enter");
            assertTrue(!returned.await(100, TimeUnit.MILLISECONDS), "Concurrent close returned early");
        } finally {
            release.countDown();
            first.join(3000);
            second.join(3000);
        }
        assertTrue(!first.isAlive() && !second.isAlive() && failure.get() == null, "Close failed: " + failure.get());
        assertTrue(interrupted.get(), "Concurrent close lost interrupt");
        once.run(calls::incrementAndGet);
        assertTrue(calls.get() == 1, "Cleanup ran more than once");

        var failed = new ShutdownWait.Once();
        var cause = new IllegalArgumentException("cleanup failure");
        try {
            failed.run(() -> {
                throw cause;
            });
            throw new AssertionError("Cleanup failure was lost");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected == cause, "Original cleanup failure was replaced");
        }
        try {
            failed.run(calls::incrementAndGet);
            throw new AssertionError("Repeated close lost cleanup failure");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getCause() == cause, "Repeated close lost failure cause");
        }
        assertTrue(calls.get() == 1, "Failed cleanup was repeated");

        var recursive = new ShutdownWait.Once();
        try {
            recursive.run(() -> recursive.run(calls::incrementAndGet));
            throw new AssertionError("Recursive shutdown accepted");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().equals("Recursive shutdown"), "Unexpected recursive shutdown error");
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
            assertTrue(expected == primary, "First shutdown failure was replaced");
            assertTrue(expected.getSuppressed().length == 1 && expected.getSuppressed()[0] == secondary,
                    "Independent shutdown failure was lost");
        }
        assertTrue(calls.get() == 2, "A shutdown failure skipped another stop action");
        ShutdownWait.stopAll(calls::incrementAndGet, calls::incrementAndGet);
        assertTrue(calls.get() == 4, "Successful shutdown actions were skipped");
    }

    @Test
    void guiWorkerCannotJoinItself() throws Exception {
        try (var workers = new GuiWorkers()) {
            var rejected = workers.commands().submit(() -> {
                try {
                    workers.close();
                    return false;
                } catch (IllegalStateException expected) {
                    return true;
                }
            });
            assertTrue(Boolean.TRUE.equals(rejected.get(5, TimeUnit.SECONDS)), "GUI worker accepted self-close");
            var next = workers.commands().submit(() -> 42);
            assertTrue(Integer.valueOf(42).equals(next.get(5, TimeUnit.SECONDS)),
                    "Rejected self-close stopped GUI lane");
        }
    }

    @Test
    void preservesShutdownDeadlineAndInterrupt() throws Exception {
        checkStopAll();
        var calls = new AtomicInteger();
        assertTrue(!ShutdownWait.awaitAll(0, millis -> {
            calls.incrementAndGet();
            return false;
        }, millis -> {
            calls.incrementAndGet();
            return true;
        }), "An unfinished worker was reported as stopped");
        assertTrue(calls.get() == 2, "A timeout skipped the next worker");

        var attempts = new AtomicInteger();
        Thread.currentThread().interrupt();
        try {
            ShutdownWait.finish("test workers", millis -> {
                assertTrue(!Thread.currentThread().isInterrupted(), "Wait entered with interrupt set");
                if (attempts.getAndIncrement() == 0)
                    throw new InterruptedException();
                return true;
            });
            assertTrue(attempts.get() == 2, "Interrupted wait was not retried");
            assertTrue(Thread.currentThread().isInterrupted(), "Interrupt was not restored");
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
                assertTrue(worker.isTerminated(), "Cleanup preceded worker termination");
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
            assertTrue(entered.await(2, TimeUnit.SECONDS), "Worker did not start");
            worker.shutdown();
            waiter.start();
            assertTrue(waiting.await(2, TimeUnit.SECONDS), "Shutdown wait did not start");
            waiter.interrupt();
            assertTrue(!finished.get(), "Shutdown returned before active work finished");
        } finally {
            release.countDown();
            worker.shutdown();
            waiter.join(3000);
        }
        assertTrue(failure.get() == null, "Shutdown wait failed: " + failure.get());
        assertTrue(finished.get() && interrupted.get(), "Shutdown did not finish and restore interrupt");
    }

    @Test
    void reportsSlowShutdownWhileStillWaiting() throws Exception {
        var logger = Logger.getLogger(ShutdownWait.class.getName());
        var reported = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var warning = new AtomicReference<String>();
        var worker = Executors.newSingleThreadExecutor();
        var waiting = Thread.ofPlatform().daemon().unstarted(() -> ShutdownWait.finish("test operations",
                ShutdownWait.named("blocked worker", ShutdownWait.executor(worker)),
                ShutdownWait.named("finished worker", _ -> true)));
        var handler = new Handler() {

            @Override
            public void publish(LogRecord record) {
                if (record.getMessage().contains("test operations")) {
                    warning.set(record.getMessage());
                    reported.countDown();
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            var task = worker.submit(() -> {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException expected) {
                    interrupted.countDown();
                    release.await();
                }
                return true;
            });
            assertTrue(entered.await(2, TimeUnit.SECONDS), "Worker did not start");
            worker.shutdownNow();
            assertTrue(interrupted.await(2, TimeUnit.SECONDS), "Worker did not receive interrupt");
            waiting.start();
            assertTrue(reported.await(12, TimeUnit.SECONDS), "Slow shutdown was not reported");
            assertTrue("Still waiting for test operations to stop after 5 s (pending: blocked worker)"
                    .equals(warning.get()), () -> "Unexpected warning: " + warning.get());
            assertTrue(waiting.isAlive(), "Shutdown stopped waiting for the worker");
            release.countDown();
            assertTrue(Boolean.TRUE.equals(task.get(3, TimeUnit.SECONDS)), "Worker did not complete after release");
        } finally {
            release.countDown();
            worker.shutdown();
            waiting.join(3000);
            logger.removeHandler(handler);
        }
        assertTrue(!waiting.isAlive(), "Shutdown did not finish after releasing the worker");
    }
}
