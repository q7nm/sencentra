package io.github.q7nm.sencentra.gui.chat;

import static io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.HISTORY;
import static io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.PROFILE;
import static io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.SIDEBAR;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.function.Supplier;

import org.gnome.glib.GLib;

import io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.Request;
import io.github.q7nm.sencentra.gui.chat.ChatSnapshotLoader.Snapshot;

final class ChatRefresh {

    @FunctionalInterface
    interface Completion {

        void apply(Request requested, Request current, Snapshot result, int accepted);
    }

    private final AtomicBoolean closed;
    private final ExecutorService queries;
    private final ChatSnapshotLoader loader;
    private final IntFunction<Request> prepare;
    private final Supplier<Request> current;
    private final Completion completion;
    private final AtomicBoolean idleScheduled = new AtomicBoolean();
    private final AtomicInteger eventChanges = new AtomicInteger();
    private final AtomicInteger fileChanges = new AtomicInteger();
    private boolean loading;
    private int dirty;

    ChatRefresh(AtomicBoolean closed, ExecutorService queries, ChatSnapshotLoader loader, IntFunction<Request> prepare,
            Supplier<Request> current, Completion completion) {
        this.closed = closed;
        this.queries = queries;
        this.loader = loader;
        this.prepare = prepare;
        this.current = current;
        this.completion = completion;
    }

    boolean loading() {
        return loading;
    }

    void invalidate(int areas) {
        if (closed.get())
            return;
        eventChanges.getAndUpdate(value -> value | areas);
        if (!idleScheduled.compareAndSet(false, true))
            return;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            idleScheduled.set(false);
            int changes = eventChanges.getAndSet(0);
            if (!closed.get() && changes != 0)
                refresh(changes);
            return false;
        });
    }

    void invalidateFiles(int areas) {
        fileChanges.getAndUpdate(value -> value | areas);
    }

    void startFilePolling() {
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT, 200, () -> {
            if (closed.get())
                return false;
            int changes = fileChanges.getAndSet(0);
            if (changes != 0)
                refresh(changes);
            return true;
        });
    }

    void refresh(int areas) {
        if (closed.get())
            return;
        dirty |= areas;
        if (loading || dirty == 0)
            return;
        loading = true;
        int batch = dirty;
        dirty = 0;
        Request requested = prepare.apply(batch);
        try {
            queries.execute(() -> {
                if (closed.get())
                    return;
                Snapshot result = loader.load(requested, batch);
                if (closed.get())
                    return;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    if (!closed.get())
                        complete(requested, result, batch);
                    return false;
                });
            });
        } catch (RejectedExecutionException failure) {
            complete(requested, new Snapshot(null, null, null, null, null, batch), batch);
        }
    }

    private void complete(Request requested, Snapshot result, int batch) {
        loading = false;
        Request latest = current.get();
        int accepted = batch;
        if (!requested.sidebar().equals(latest.sidebar()))
            accepted &= ~SIDEBAR;
        if (!requested.history().equals(latest.history()))
            accepted &= ~HISTORY;
        if (requested.history().generation() != latest.history().generation())
            accepted &= ~PROFILE;
        dirty |= batch & ~accepted;
        completion.apply(requested, latest, result, accepted);
        refresh(0);
    }
}
