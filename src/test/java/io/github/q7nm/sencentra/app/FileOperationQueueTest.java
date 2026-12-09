package io.github.q7nm.sencentra.app;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.q7nm.sencentra.files.model.FileWorkProgress;

@Tag("component")
@Tag("file-spool")
@Timeout(180)
final class FileOperationQueueTest {

    @Test
    void tracksOperationsAndBoundsShutdown() throws Exception {
        var notifications = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var queue = new FileOperationQueue(notifications::incrementAndGet);
        try {
            var first = queue.submit(FileOperations.Kind.OFFER, "peer", progress -> {
                progress.update(FileWorkProgress.Phase.HASHING, 4, 10);
                entered.countDown();
                if (!release.await(10, TimeUnit.SECONDS))
                    throw new IllegalStateException("Test release timeout");
                return "transfer";
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS), "worker not started");
            var snapshot = queue.snapshots().getFirst();
            assertTrue(snapshot.operationId().equals(first.operationId())
                    && snapshot.phase() == FileWorkProgress.Phase.HASHING && snapshot.processedBytes() == 4
                    && snapshot.totalBytes() == 10, "running snapshot");
            var pending = new ArrayList<FileOperations.Operation<Integer>>();
            for (int i = 0; i < FileOperationQueue.CAPACITY; i++) {
                int value = i;
                pending.add(queue.submit(FileOperations.Kind.REMOVE, "file", progress -> value));
            }
            assertTrue(queue.snapshots().size() == FileOperationQueue.CAPACITY + 1, "active queue size");
            assertTrue(queue.snapshots().stream().skip(1).allMatch(s -> s.phase() == FileWorkProgress.Phase.QUEUED),
                    "queued snapshot");
            reject(queue.submit(FileOperations.Kind.OFFER, "peer", progress -> "unexpected"),
                    RejectedExecutionException.class);
            release.countDown();
            assertTrue(first.completion().toCompletableFuture().get(5, TimeUnit.SECONDS).equals("transfer"),
                    "first result");
            for (int i = 0; i < pending.size(); i++)
                assertTrue(pending.get(i).completion().toCompletableFuture().get(5, TimeUnit.SECONDS) == i,
                        "queued result");
            assertTrue(queue.snapshots().isEmpty(), "completed snapshots retained");
            assertTrue(notifications.get() > 0, "refresh notifications missing");
            var failure = queue.submit(FileOperations.Kind.EXPORT, "file", progress -> {
                throw new IOException("expected");
            });
            reject(failure, IOException.class);
            assertTrue(queue.snapshots().isEmpty(), "failed snapshot retained");
            reject(queue.submit(FileOperations.Kind.REMOVE, "file", progress -> {
                queue.close();
                return null;
            }), IllegalStateException.class);
            var afterSelfClose = queue.submit(FileOperations.Kind.REMOVE, "file", progress -> 42);
            assertTrue(afterSelfClose.completion().toCompletableFuture().get(5, TimeUnit.SECONDS) == 42,
                    "Rejected self-close stopped the queue");
        } finally {
            release.countDown();
            queue.close();
        }

        var closing = new FileOperationQueue(() -> {
        });
        var running = new CountDownLatch(1);
        var active = closing.submit(FileOperations.Kind.OFFER, "peer", progress -> {
            running.countDown();
            new CountDownLatch(1).await();
            return null;
        });
        try {
            assertTrue(running.await(5, TimeUnit.SECONDS), "shutdown fixture not running");
            var pending = closing.submit(FileOperations.Kind.REMOVE, "file", progress -> {
                throw new AssertionError("queued operation ran during shutdown");
            });
            closing.close();
            reject(active, InterruptedException.class);
            reject(pending, RejectedExecutionException.class);
            assertTrue(closing.snapshots().isEmpty(), "shutdown retained operations");
            reject(closing.submit(FileOperations.Kind.OFFER, "peer", progress -> null),
                    RejectedExecutionException.class);
        } finally {
            closing.close();
        }
    }

    private static void reject(FileOperations.Operation<?> operation, Class<? extends Throwable> expected)
            throws Exception {
        try {
            operation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } catch (ExecutionException error) {
            if (expected.isInstance(error.getCause()))
                return;
            throw error;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }
}
