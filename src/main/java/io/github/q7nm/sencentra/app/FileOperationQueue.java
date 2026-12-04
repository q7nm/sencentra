package io.github.q7nm.sencentra.app;

import io.github.q7nm.sencentra.files.model.FileWorkProgress;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class FileOperationQueue implements AutoCloseable {
    static final int CAPACITY = 8;

    @FunctionalInterface
    interface Work<T> {
        T run(FileWorkProgress progress) throws Exception;
    }

    private final Runnable changed;
    private final LinkedHashMap<String, FileOperations.Snapshot> active = new LinkedHashMap<>();
    private volatile Thread workerThread;
    private final ThreadPoolExecutor executor;
    private boolean closed;

    FileOperationQueue(Runnable changed) {
        this(changed, "sencentra-local-file-work");
    }

    FileOperationQueue(Runnable changed, String threadName) {
        this.changed = Objects.requireNonNull(changed);
        executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(CAPACITY), task -> {
                    Thread thread = new Thread(task, threadName);
                    thread.setDaemon(true);
                    workerThread = thread;
                    return thread;
                });
    }

    synchronized List<FileOperations.Snapshot> snapshots() {
        return List.copyOf(active.values());
    }

    <T> FileOperations.Operation<T> submit(FileOperations.Kind kind, String target, Work<T> work) {
        Objects.requireNonNull(work);
        var job = new Job<T>(kind, target, work);
        synchronized (this) {
            if (closed || active.size() >= CAPACITY + 1) {
                job.result.completeExceptionally(new RejectedExecutionException(
                        closed ? "File operations closed" : "File operation queue full"));
                return job.handle();
            }
            active.put(job.id, new FileOperations.Snapshot(job.id, kind, target, FileWorkProgress.Phase.QUEUED, 0, -1));
            try {
                executor.execute(job);
            } catch (RejectedExecutionException error) {
                active.remove(job.id);
                job.result.completeExceptionally(error);
                return job.handle();
            }
        }
        signal();
        return job.handle();
    }

    private void signal() {
        try {
            changed.run();
        } catch (RuntimeException ignored) {
        }
    }

    private final class Job<T> implements Runnable {
        private final String id = UUID.randomUUID().toString();
        private final FileOperations.Kind kind;
        private final String target;
        private final Work<T> work;
        private final CompletableFuture<T> result = new CompletableFuture<>();
        private long lastSignal;
        private FileWorkProgress.Phase lastPhase;

        private Job(FileOperations.Kind kind, String target, Work<T> work) {
            this.kind = Objects.requireNonNull(kind);
            this.target = Objects.requireNonNull(target);
            this.work = work;
        }

        private FileOperations.Operation<T> handle() {
            return new FileOperations.Operation<>(id, result.minimalCompletionStage());
        }

        private void update(FileWorkProgress.Phase phase, long done, long total) {
            var snapshot = new FileOperations.Snapshot(id, kind, target, phase, done, total);
            synchronized (FileOperationQueue.this) {
                if (!active.containsKey(id))
                    return;
                active.put(id, snapshot);
            }
            long now = System.nanoTime();
            if (lastPhase != phase || now - lastSignal >= TimeUnit.MILLISECONDS.toNanos(100) || done == total) {
                lastSignal = now;
                lastPhase = phase;
                signal();
            }
        }

        @Override
        public void run() {
            T value;
            try {
                FileWorkProgress.report(this::update, FileWorkProgress.Phase.APPLYING, 0, -1);
                value = work.run(this::update);
            } catch (Throwable error) {
                fail(error);
                if (error instanceof Error fatal)
                    throw fatal;
                return;
            }
            finish();
            result.complete(value);
        }

        private void finish() {
            synchronized (FileOperationQueue.this) {
                active.remove(id);
            }
            signal();
        }

        private void fail(Throwable error) {
            finish();
            result.completeExceptionally(error);
        }
    }

    @Override
    public void close() {
        List<Runnable> abandoned;
        synchronized (this) {
            if (closed)
                return;
            closed = true;
            abandoned = executor.shutdownNow();
        }
        for (Runnable task : abandoned) {
            if (task instanceof FileOperationQueue.Job<?> job)
                job.fail(new RejectedExecutionException("File operations closed"));
        }
        if (Thread.currentThread() == workerThread)
            return;
        boolean interrupted = false;
        try {
            while (!executor.isTerminated()) {
                try {
                    executor.awaitTermination(1, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }
}
