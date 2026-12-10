package io.github.q7nm.sencentra.app.profile;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;

import io.github.q7nm.sencentra.identity.NodeIdentity;

public final class ProfileRefreshQueue {

    private static final int MAX_QUEUED = 256, MAX_TRACKED = 2048, MAX_PENDING = 2;
    private static final long INTERVAL = TimeUnit.SECONDS.toNanos(60);
    private final LinkedHashSet<String> priority = new LinkedHashSet<>(), waiting = new LinkedHashSet<>();
    private int priorityStreak;
    private final HashSet<String> pending = new HashSet<>();
    private final LinkedHashMap<String, Long> attempts = new LinkedHashMap<>();
    private boolean closed;

    public synchronized void offer(Collection<String> peers) {
        enqueue(peers, true);
    }

    public synchronized void offerBackground(Collection<String> peers) {
        enqueue(peers, false);
    }

    private void enqueue(Collection<String> peers, boolean urgent) {
        if (closed)
            return;
        long now = System.nanoTime();
        for (String peer : peers) {
            if (peer == null || !NodeIdentity.isCanonicalId(peer) || pending.contains(peer))
                continue;
            Long last = attempts.get(peer);
            if (last != null && now - last < INTERVAL)
                continue;
            if (urgent) {
                if (priority.size() >= MAX_QUEUED / 2)
                    break;
                waiting.remove(peer);
                priority.add(peer);
            } else if (!priority.contains(peer) && waiting.size() < MAX_QUEUED / 2)
                waiting.add(peer);
        }
    }

    public void tick(Predicate<String> allowed, Function<String, ? extends CompletionStage<?>> request) {
        String peer;
        synchronized (this) {
            if (closed || pending.size() >= MAX_PENDING)
                return;
            peer = null;
            while (!waiting.isEmpty() || !priority.isEmpty()) {
                boolean urgent = !priority.isEmpty() && (waiting.isEmpty() || priorityStreak < 3);
                String candidate = urgent ? priority.removeFirst() : waiting.removeFirst();
                if (!allowed.test(candidate))
                    continue;
                priorityStreak = urgent ? Math.min(3, priorityStreak + 1) : 0;
                peer = candidate;
                break;
            }
            if (peer == null)
                return;
            pending.add(peer);
            attempts.remove(peer);
            attempts.put(peer, System.nanoTime());
            while (attempts.size() > MAX_TRACKED)
                attempts.pollFirstEntry();
        }
        String target = peer;
        try {
            CompletionStage<?> stage = request.apply(target);
            if (stage == null) {
                complete(target);
                return;
            }
            stage.whenComplete((value, error) -> complete(target));
        } catch (RuntimeException error) {
            complete(target);
        }
    }

    private synchronized void complete(String peer) {
        pending.remove(peer);
    }

    public synchronized void close() {
        closed = true;
        priority.clear();
        waiting.clear();
        pending.clear();
        attempts.clear();
    }
}
