package io.github.q7nm.sencentra.app;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class AppEventBus implements AutoCloseable {

    private final List<Subscription> subscriptions = new CopyOnWriteArrayList<>();
    private final Set<Class<? extends AppEvent>> pendingRefreshes = new HashSet<>();
    static final int DETAIL_LIMIT = 128;
    private static final int MAX_SUBSCRIPTIONS = 32;
    private int pendingDetails;
    private long droppedDetails;
    private final ThreadPoolExecutor dispatcher = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(DETAIL_LIMIT + 16), task -> {
                Thread thread = new Thread(task, "sencentra-events");
                thread.setDaemon(true);
                return thread;
            });

    private volatile boolean closed;

    public synchronized Runnable subscribe(Consumer<AppEvent> listener) {
        Objects.requireNonNull(listener);
        if (closed)
            throw new IllegalStateException("Event bus is closed");

        if (subscriptions.size() >= MAX_SUBSCRIPTIONS)
            throw new IllegalStateException("Event subscription limit reached");
        Subscription subscription = new Subscription(listener);
        subscriptions.add(subscription);
        return () -> subscriptions.remove(subscription);
    }

    public synchronized void publish(AppEvent event) {
        Objects.requireNonNull(event);
        if (closed || subscriptions.isEmpty())
            return;

        boolean refresh = !(event instanceof AppEvent.MessageReceived)
                && !(event instanceof AppEvent.MessageDelivered)
                && !(event instanceof AppEvent.NotificationRequested);
        Class<? extends AppEvent> type = event.getClass();
        if (refresh && !pendingRefreshes.add(type))
            return;
        if (!refresh) {
            if (pendingDetails >= DETAIL_LIMIT) {
                droppedDetails++;
                publish(new AppEvent.ConversationsChanged());
                return;
            }
            pendingDetails++;
        }

        List<Subscription> targets = List.copyOf(subscriptions);
        dispatcher.execute(() -> {
            synchronized (this) {
                if (closed)
                    return;
                if (refresh)
                    pendingRefreshes.remove(type);
                else
                    pendingDetails--;
            }

            for (Subscription subscription : targets) {
                if (closed)
                    return;
                if (!subscriptions.contains(subscription))
                    continue;
                try {
                    subscription.listener.accept(event);
                } catch (RuntimeException exception) {
                    System.err.println("[sencentra] Application event listener failed: "
                            + exception.getMessage());
                }
            }
        });
    }

    public synchronized long droppedDetails() {
        return droppedDetails;
    }

    @Override
    public synchronized void close() {
        if (closed)
            return;
        closed = true;
        subscriptions.clear();
        pendingRefreshes.clear();
        pendingDetails = 0;
        dispatcher.shutdownNow();
    }

    boolean awaitTermination(long millis) throws InterruptedException {
        return dispatcher.awaitTermination(millis, TimeUnit.MILLISECONDS);
    }

    private static final class Subscription {
        private final Consumer<AppEvent> listener;

        private Subscription(Consumer<AppEvent> listener) {
            this.listener = listener;
        }
    }
}
