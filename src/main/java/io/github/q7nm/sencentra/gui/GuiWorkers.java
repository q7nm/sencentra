package io.github.q7nm.sencentra.gui;

import io.github.q7nm.sencentra.concurrent.ShutdownWait;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class GuiWorkers implements AutoCloseable {

    private final ThreadLocal<Boolean> workerThread = new ThreadLocal<>();
    private final ExecutorService commands = lane("commands", 128);
    private final ExecutorService queries = lane("queries", 8);
    private final ExecutorService observations = lane("observations", 8);
    private final ExecutorService search = lane("search", 16);
    private final ExecutorService media = lane("media", 2);
    private final ExecutorService dialogs = lane("dialogs", 16);
    private Runnable cleanup = () -> {
    };
    private final ShutdownWait.Once shutdown = new ShutdownWait.Once();

    public ExecutorService commands() {
        return commands;
    }

    public ExecutorService queries() {
        return queries;
    }

    public ExecutorService observations() {
        return observations;
    }

    public ExecutorService search() {
        return search;
    }

    public ExecutorService media() {
        return media;
    }

    public ExecutorService dialogs() {
        return dialogs;
    }

    public void afterCommands(Runnable action) {
        cleanup = Objects.requireNonNull(action);
    }

    private ExecutorService lane(String name, int capacity) {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                task -> Thread.ofPlatform().name("sencentra-gui-" + name).unstarted(() -> {
                    workerThread.set(true);
                    try {
                        task.run();
                    } finally {
                        workerThread.remove();
                    }
                }),
                new ThreadPoolExecutor.AbortPolicy());
    }

    public boolean isTerminated() {
        return commands.isTerminated() && queries.isTerminated() && observations.isTerminated()
                && search.isTerminated() && media.isTerminated() && dialogs.isTerminated();
    }

    @Override
    public void close() {
        if (Boolean.TRUE.equals(workerThread.get()))
            throw new IllegalStateException("GUI worker cannot close its own executors");
        shutdown.run(this::closeResources);
    }

    private void closeResources() {
        List<ExecutorService> lanes = List.of(commands, queries, observations, search, media, dialogs);
        ShutdownWait.stopAll(commands::shutdown, queries::shutdown, observations::shutdown, search::shutdown,
                media::shutdown, dialogs::shutdown);
        ShutdownWait.finish("GUI operations", lanes.stream().map(ShutdownWait::executor)
                .toArray(ShutdownWait.Awaiter[]::new));
        cleanup.run();
    }
}
