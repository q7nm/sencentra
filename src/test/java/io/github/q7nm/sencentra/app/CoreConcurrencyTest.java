package io.github.q7nm.sencentra.app;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.peer.PeerAddress;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

@Tag("component")
@Tag("core-hardening")
@Timeout(180)
final class CoreConcurrencyTest {

    private static void dispatch(RecipientOutbox queue, RecipientOutbox.Pending pending, Consumer<Message> delivery)
            throws SQLException {
        queue.dispatch(pending, (message, send, fallback) -> {
            delivery.accept(message);
            return CompletableFuture.completedFuture(null);
        });
    }

    @Test
    void pendingPreparationReleasesSendWorkers() throws Exception {
        var waiting = new CompletableFuture<Void>();
        var preparing = new CountDownLatch(8);
        var sent = new CountDownLatch(1);
        var phases = new AtomicInteger();
        var now = System.currentTimeMillis();
        var messages = new ArrayList<Message>();
        for (int i = 0; i < 9; i++)
            messages.add(new Message("message-" + i, "source", "recipient-" + i, new byte[0], new byte[] { 1 }, now,
                    "QUEUED"));
        try (var queue = new RecipientOutbox(8, 32)) {
            queue.dispatch(excluded -> messages.stream().filter(message -> !excluded.contains(message.destinationId()))
                    .findFirst(), (message, send, fallback) -> {
                        if ("message-8".equals(message.messageId()))
                            return CompletableFuture.runAsync(sent::countDown, send);
                        preparing.countDown();
                        return waiting.thenRunAsync(phases::incrementAndGet, send);
                    });
            assertTrue(preparing.await(5, TimeUnit.SECONDS), "Slow route preparations not started");
            assertTrue(sent.await(5, TimeUnit.SECONDS), "Ready recipient blocked by route preparation");
            assertTrue(phases.get() == 0, "Slow recipients unexpectedly completed preparation");
        } finally {
            waiting.cancel(false);
        }
    }

    @Test
    void slowRecipientDoesNotBlockOthers(@TempDir Path root) throws Exception {
        try {
            var database = new DatabaseManager(root.resolve("sencentra.db"));
            database.initialize();
            var storage = new MessageStorage(database);
            String source = "a".repeat(64), slow = "b".repeat(64), fast = "c".repeat(64);
            long now = System.currentTimeMillis();
            for (var message : List.of(
                    new Message("slow-1", source, slow, new byte[0], new byte[] { 1 }, now - 4, "QUEUED", false, true),
                    new Message("slow-2", source, slow, new byte[0], new byte[] { 1 }, now - 3, "QUEUED", false),
                    new Message("fast-1", source, fast, new byte[0], new byte[] { 1 }, now - 2, "QUEUED", false),
                    new Message("fast-2", source, fast, new byte[0], new byte[] { 1 }, now - 1, "QUEUED", false))) {
                storage.saveMessage(message);
            }
            assertTrue(storage.findNextPending(source, now, Set.of()).orElseThrow().messageId().equals("slow-1"),
                    "Pending order");
            assertTrue(storage.findNextPending(source, now, Set.of(slow)).orElseThrow().messageId().equals("fast-1"),
                    "Recipient exclusion");
            assertTrue(storage.findNextPending(source, now, Set.of(slow, fast)).isEmpty(),
                    "Excluded recipient selected");
            var slowStarted = new CountDownLatch(1);
            var releaseSlow = new CountDownLatch(1);
            var fastStarted = new CountDownLatch(1);
            var releaseFast = new CountDownLatch(1);
            var fastSecond = new CountDownLatch(1);
            var slowSecond = new CountDownLatch(1);
            var failure = new AtomicReference<Throwable>();
            var seen = new ConcurrentLinkedQueue<String>();
            try (var queue = new RecipientOutbox(2, 2)) {
                RecipientOutbox.Pending pending = excluded -> storage.findNextPending(source,
                        System.currentTimeMillis(), excluded);
                Consumer<Message> deliver = message -> {
                    try {
                        long tick = System.currentTimeMillis();
                        assertTrue(storage.reserveAttempt(message.messageId(), tick, tick + 60000),
                                "Duplicate reservation");
                        seen.add(message.messageId());
                        switch (message.messageId()) {
                            case "slow-1" -> {
                                slowStarted.countDown();
                                releaseSlow.await();
                            }
                            case "fast-1" -> {
                                fastStarted.countDown();
                                releaseFast.await();
                            }
                            case "fast-2" -> fastSecond.countDown();
                            case "slow-2" -> slowSecond.countDown();
                            default -> throw new AssertionError("Unexpected delivery");
                        }
                    } catch (Throwable e) {
                        failure.compareAndSet(null, e);
                    }
                };
                try {
                    dispatch(queue, pending, deliver);
                    assertTrue(slowStarted.await(5, TimeUnit.SECONDS), "Slow recipient never started");
                    assertTrue(fastStarted.await(5, TimeUnit.SECONDS), "Fast recipient blocked by slow recipient");
                    dispatch(queue, pending, deliver);
                    assertTrue(seen.size() == 2, "Concurrent attempts for a single recipient");
                    releaseFast.countDown();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (fastSecond.getCount() != 0 && System.nanoTime() < deadline) {
                        dispatch(queue, pending, deliver);
                        fastSecond.await(20, TimeUnit.MILLISECONDS);
                    }
                    assertTrue(fastSecond.getCount() == 0, "Second fast message blocked by slow recipient");
                    assertTrue(slowSecond.getCount() == 1, "Second slow message ran before first completed");
                    releaseSlow.countDown();
                    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (slowSecond.getCount() != 0 && System.nanoTime() < deadline) {
                        dispatch(queue, pending, deliver);
                        slowSecond.await(20, TimeUnit.MILLISECONDS);
                    }
                    assertTrue(slowSecond.getCount() == 0, "Slow recipient did not resume");
                    assertTrue(failure.get() == null, "Delivery worker failure: " + failure.get());
                } finally {
                    releaseSlow.countDown();
                    releaseFast.countDown();
                }
                queue.close();
                assertTrue(queue.awaitTermination(5000), "Outbox workers did not terminate");
            }
        } finally {
            try (var files = Files.walk(root)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(file);
            }
        }
    }

    private static void checkEndpointRetries() {
        var retries = new EndpointRetryCache();
        var old = new PeerAddress("old", "192.168.1.135", 57726, null);
        var moved = new PeerAddress("old", "192.168.1.135", 57727, null);
        var replacement = new PeerAddress("new", "192.168.1.135", 57726, null);
        long now = 1000;
        assertTrue(retries.ready(old, now), "First endpoint attempt denied");
        retries.failed(old, now);
        assertTrue(!retries.ready(old, now), "Failed endpoint retried immediately");
        assertTrue(retries.ready(moved, now), "New port was blocked");
        assertTrue(retries.ready(replacement, now), "Another Node ID at the same endpoint was blocked");
        assertTrue(retries.ready(old, now + EndpointRetryCache.FIRST_DELAY), "Endpoint never recovered");
        now += EndpointRetryCache.FIRST_DELAY;
        retries.failed(old, now);
        assertTrue(!retries.ready(old, now + EndpointRetryCache.FIRST_DELAY), "Repeated failures did not back off");
        retries.succeeded(old);
        assertTrue(retries.ready(old, now), "Successful connection did not reset backoff");
        var v6 = new PeerAddress("old", "[FD05::1]", 57726, null);
        var same = new PeerAddress("old", "fd05::1", 57726, null);
        retries.failed(v6, now);
        assertTrue(!retries.ready(same, now), "Equivalent host spelling bypassed backoff");
        for (int i = 0; i < EndpointRetryCache.CAPACITY; i++) {
            retries.failed(new PeerAddress("peer-" + i, "localhost", 57725, null), now);
        }
        assertTrue(retries.ready(v6, now), "Failure cache did not evict old entries");
    }

    @Test
    void reachableRecipientWakesRetry(@TempDir Path root) throws Exception {
        try {
            var database = new DatabaseManager(root.resolve("sencentra.db"));
            database.initialize();
            var storage = new MessageStorage(database);
            String source = "a".repeat(64), peer = "b".repeat(64), other = "c".repeat(64);
            long now = System.currentTimeMillis();
            for (var message : List.of(
                    new Message("queued", source, peer, new byte[0], new byte[] { 1 }, now - 4, "QUEUED"),
                    new Message("sent", source, peer, new byte[] { 1 }, new byte[] { 1 }, now - 3, "SENT"),
                    new Message("other", source, other, new byte[0], new byte[] { 1 }, now - 2, "QUEUED"),
                    new Message("terminal", source, peer, new byte[] { 1 }, new byte[] { 1 }, now - 1, "DELIVERED"))) {
                storage.saveMessage(message);
            }
            for (String id : List.of("queued", "sent", "other"))
                assertTrue(storage.reserveAttempt(id, now, now + 120000), "Cannot reserve " + id);
            try (var queue = new RecipientOutbox(1, 1)) {
                RecipientOutbox.Wake reset = recipients -> storage.wakePendingRecipients(source, recipients, now);
                queue.refreshReachability(Set.of(), Set.of(), reset);
                assertTrue(storage.findNextPending(source, now, Set.of()).isEmpty(), "Offline retry was reset");
                queue.refreshReachability(Set.of(), Set.of(peer), reset);
                assertTrue(storage.findNextPending(source, now, Set.of()).orElseThrow().messageId().equals("queued"),
                        "Route did not wake queue");
                assertTrue(storage.reserveAttempt("queued", now, now + 120000), "Cannot reserve woken message");
                assertTrue(storage.findNextPending(source, now, Set.of()).orElseThrow().messageId().equals("sent"),
                        "SENT retry not woken");
                assertTrue(storage.reserveAttempt("sent", now, now + 120000), "Cannot reserve sent");
                queue.refreshReachability(Set.of(), Set.of(peer), reset);
                assertTrue(storage.findNextPending(source, now, Set.of()).isEmpty(), "Stable route reset cooldown");
                queue.refreshReachability(Set.of(peer), Set.of(peer), reset);
                assertTrue(storage.findNextPending(source, now, Set.of()).orElseThrow().destinationId().equals(peer),
                        "Direct connection did not wake");
                for (String id : List.of("queued", "sent"))
                    assertTrue(storage.reserveAttempt(id, now, now + 120000), "Cannot reserve direct");
                queue.refreshReachability(Set.of(), Set.of(), reset);
                queue.refreshReachability(Set.of(peer), Set.of(), reset);
                assertTrue(storage.findNextPending(source, now, Set.of()).orElseThrow().destinationId().equals(peer),
                        "Reconnect did not wake");
                assertTrue(storage.findNextPending(source, now, Set.of(peer)).isEmpty(),
                        "Other recipient cooldown reset");
                var started = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var done = new CountDownLatch(1);
                var failure = new AtomicReference<Throwable>();
                try {
                    dispatch(queue, excluded -> storage.findNextPending(source, now, excluded), message -> {
                        try {
                            assertTrue(storage.reserveAttempt(message.messageId(), now, now + 120000),
                                    "Active reservation failed");
                            started.countDown();
                            release.await();
                        } catch (Throwable error) {
                            failure.set(error);
                        } finally {
                            done.countDown();
                        }
                    });
                    assertTrue(started.await(5, TimeUnit.SECONDS), "Active recipient never started");
                    queue.refreshReachability(Set.of(), Set.of(), reset);
                    var resets = new AtomicInteger();
                    RecipientOutbox.Wake counted = recipients -> {
                        resets.incrementAndGet();
                        reset.reset(recipients);
                    };
                    queue.refreshReachability(Set.of(peer), Set.of(), counted);
                    assertTrue(resets.get() == 0, "Reset during active delivery");
                    release.countDown();
                    assertTrue(done.await(5, TimeUnit.SECONDS), "Active delivery did not finish");
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (resets.get() == 0 && System.nanoTime() < deadline) {
                        queue.refreshReachability(Set.of(peer), Set.of(), counted);
                        if (resets.get() == 0)
                            Thread.sleep(10);
                    }
                    assertTrue(failure.get() == null && resets.get() == 1, "Deferred reset after active delivery");
                } finally {
                    release.countDown();
                }
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void eventShutdownRejectsNewWork() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var delivered = new AtomicInteger();
        try (var events = new AppEventBus()) {
            events.subscribe(event -> {
                delivered.incrementAndGet();
                entered.countDown();
                boolean interrupted = false;
                try {
                    for (;;) {
                        try {
                            release.await();
                            return;
                        } catch (InterruptedException error) {
                            interrupted = true;
                        }
                    }
                } finally {
                    if (interrupted)
                        Thread.currentThread().interrupt();
                }
            });
            try {
                events.publish(new AppEvent.MessageDelivered("active"));
                assertTrue(entered.await(2, TimeUnit.SECONDS), "Event listener not started");
                events.publish(new AppEvent.MessageDelivered("queued"));
                events.close();
                assertTrue(!events.awaitTermination(50), "Active listener was not awaited");
                events.publish(new AppEvent.MessageDelivered("after-close"));
            } finally {
                release.countDown();
            }
            assertTrue(events.awaitTermination(2000), "Event listener did not terminate");
            assertTrue(delivered.get() == 1, "Closed event bus dispatched more events");
        }
    }

    @Test
    void maintenanceLanesRemainIndependent() throws Exception {
        var maintenance = new NetworkMaintenance();
        var storageEntered = new CountDownLatch(1);
        var gossipEntered = new CountDownLatch(1);
        var timerTicks = new CountDownLatch(2);
        var pingWhileBlocked = new CountDownLatch(1);
        var timerWhileBlocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var storageCalls = new AtomicInteger();
        var gossipCalls = new AtomicInteger();
        var duplicateCalls = new AtomicInteger();
        Runnable idle = () -> {
        };
        Runnable slowStorage = () -> {
            storageCalls.incrementAndGet();
            storageEntered.countDown();
            waitForRelease(release);
        };
        Runnable slowGossip = () -> {
            gossipCalls.incrementAndGet();
            gossipEntered.countDown();
            waitForRelease(release);
        };
        try {
            maintenance.start(idle, () -> {
                timerTicks.countDown();
                if (gossipEntered.getCount() == 0 && storageEntered.getCount() == 0)
                    timerWhileBlocked.countDown();
            }, idle, idle, slowStorage, () -> {
                if (gossipEntered.getCount() == 0 && storageEntered.getCount() == 0)
                    pingWhileBlocked.countDown();
            }, slowGossip, idle);
            maintenance.start(duplicateCalls::incrementAndGet, duplicateCalls::incrementAndGet,
                    duplicateCalls::incrementAndGet, duplicateCalls::incrementAndGet, duplicateCalls::incrementAndGet,
                    duplicateCalls::incrementAndGet, duplicateCalls::incrementAndGet, duplicateCalls::incrementAndGet);
            assertTrue(storageEntered.await(5, TimeUnit.SECONDS), "Storage maintenance did not start");
            assertTrue(timerTicks.await(5, TimeUnit.SECONDS), "Storage blocked maintenance timers");
            assertTrue(gossipEntered.await(10, TimeUnit.SECONDS), "Storage blocked gossip");
            assertTrue(timerWhileBlocked.await(5, TimeUnit.SECONDS), "Blocked gossip stopped maintenance timers");
            assertTrue(pingWhileBlocked.await(20, TimeUnit.SECONDS), "Gossip or storage blocked ping");
            assertTrue(storageCalls.get() == 1 && gossipCalls.get() == 1, "Overlapping maintenance cycle");
            assertTrue(duplicateCalls.get() == 0, "Maintenance registered twice");
            maintenance.stop();
            assertTrue(!maintenance.awaitTermination(100), "Maintenance returned while work was active");
        } finally {
            release.countDown();
            maintenance.stop();
            assertTrue(maintenance.awaitTermination(5000), "Maintenance workers did not stop");
        }
        assertTrue(storageCalls.get() == 1 && gossipCalls.get() == 1, "Maintenance ran after stop");
    }

    private static void waitForRelease(CountDownLatch release) {
        boolean interrupted = false;
        try {
            for (;;) {
                try {
                    release.await();
                    return;
                } catch (InterruptedException error) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    @Test
    void boundsQueuesAndCancelsPendingWork() throws Exception {
        checkEndpointRetries();
        try (var tasks = new BoundedTasks("sencentra-test-queue", 1, 2)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var running = tasks.submit(() -> {
                entered.countDown();
                release.await();
                return 1;
            });
            assertTrue(entered.await(2, TimeUnit.SECONDS), "Task never started");
            var second = tasks.submit(() -> 2);
            var third = tasks.submit(() -> 3);
            var rejected = tasks.submit(() -> 4);
            assertTrue(rejected.isCompletedExceptionally(), "Queue overflow accepted");
            release.countDown();
            assertTrue(running.get(2, TimeUnit.SECONDS) == 1 && second.get(2, TimeUnit.SECONDS) == 2
                    && third.get(2, TimeUnit.SECONDS) == 3, "Queue execution");
            var started = new CountDownLatch(1);
            var active = tasks.submit(() -> {
                started.countDown();
                new CountDownLatch(1).await();
                return 5;
            });
            assertTrue(started.await(2, TimeUnit.SECONDS), "Closing task not started");
            var queued = tasks.submit(() -> 6);
            tasks.close();
            assertTrue(active.isCompletedExceptionally() && queued.isCompletedExceptionally(),
                    "Close left unresolved tasks");
            assertTrue(tasks.awaitTermination(2000), "Worker did not terminate");
            assertTrue(tasks.submit(() -> 7).isCompletedExceptionally(), "Closed queue accepted work");
        }
        try (var events = new AppEventBus()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var refresh = new CountDownLatch(1);
            var delivered = new AtomicInteger();
            var first = new AtomicBoolean(true);
            events.subscribe(event -> {
                if (event instanceof AppEvent.MessageDelivered) {
                    delivered.incrementAndGet();
                    if (first.compareAndSet(true, false)) {
                        entered.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
                if (event instanceof AppEvent.ConversationsChanged)
                    refresh.countDown();
            });
            events.publish(new AppEvent.MessageDelivered("first"));
            assertTrue(entered.await(2, TimeUnit.SECONDS), "Listener not started");
            for (int i = 0; i < 10000; i++)
                events.publish(new AppEvent.MessageDelivered("overflow-" + i));
            assertTrue(events.droppedDetails() == 10000 - AppEventBus.DETAIL_LIMIT, "Event overflow accounting");
            release.countDown();
            assertTrue(refresh.await(5, TimeUnit.SECONDS), "Refresh lost during event overload");
            assertTrue(delivered.get() == 1 + AppEventBus.DETAIL_LIMIT, "Unexpected number of detailed events");
        }
    }
}
