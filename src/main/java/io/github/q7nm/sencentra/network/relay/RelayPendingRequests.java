package io.github.q7nm.sencentra.network.relay;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Independent bounded registry for one relay operation family. */
final class RelayPendingRequests<P> {
    private final ConcurrentHashMap<String, P> entries = new ConcurrentHashMap<>();
    private final int limit;
    private final long timeoutSeconds;

    RelayPendingRequests(int limit, long timeoutSeconds) {
        this.limit = limit;
        this.timeoutSeconds = timeoutSeconds;
    }

    boolean register(String id, P entry, CompletableFuture<?> future) {
        synchronized (entries) {
            if (entries.size() >= limit)
                return false;
            entries.put(id, entry);
        }
        future.orTimeout(timeoutSeconds, TimeUnit.SECONDS).whenComplete((value, error) -> entries.remove(id, entry));
        return true;
    }

    @Nullable
    P get(String id) {
        return entries.get(id);
    }
}
