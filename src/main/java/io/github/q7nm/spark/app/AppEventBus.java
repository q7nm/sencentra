package io.github.q7nm.spark.app;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class AppEventBus implements AutoCloseable {

    private final List<Subscription> subscriptions = new CopyOnWriteArrayList<>();
    private final Set<Class<? extends AppEvent>> pendingRefreshes = new HashSet<>();
    private final ExecutorService dispatcher = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "spark-events");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean closed;

    public synchronized Runnable subscribe(Consumer<AppEvent> listener) {
        Objects.requireNonNull(listener);
        if (closed) throw new IllegalStateException("Event bus is closed");

        Subscription subscription = new Subscription(listener);
        subscriptions.add(subscription);
        return () -> subscriptions.remove(subscription);
    }

    public synchronized void publish(AppEvent event) {
        Objects.requireNonNull(event);
        if (closed || subscriptions.isEmpty()) return;

        boolean refresh = !(event instanceof AppEvent.MessageReceived)
                && !(event instanceof AppEvent.MessageDelivered)
                && !(event instanceof AppEvent.NotificationRequested);
        Class<? extends AppEvent> type = event.getClass();
        if (refresh && !pendingRefreshes.add(type)) return;

        List<Subscription> targets = List.copyOf(subscriptions);
        dispatcher.execute(() -> {
            if (refresh) {
                synchronized (this) {
                    pendingRefreshes.remove(type);
                }
            }

            for (Subscription subscription : targets) {
                if (closed) return;
                if (!subscriptions.contains(subscription)) continue;
                try {
                    subscription.listener.accept(event);
                } catch (RuntimeException exception) {
                    System.err.println("[spark] Application event listener failed: "
                            + exception.getMessage());
                }
            }
        });
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        subscriptions.clear();
        pendingRefreshes.clear();
        dispatcher.shutdownNow();
    }

    private static final class Subscription {
        private final Consumer<AppEvent> listener;

        private Subscription(Consumer<AppEvent> listener) {
            this.listener = listener;
        }
    }
}
