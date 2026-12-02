package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.gui.widgets.ConnectionRoute;
import io.github.q7nm.spark.gui.widgets.UiUpdates;
import org.gnome.glib.GLib;
import org.gnome.gtk.Label;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Updates only the connection label, never the chat history or the header layout. */
final class ChatRouteIndicator {
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final AtomicBoolean closed;
    private final Label label;
    private final AtomicBoolean dirty = new AtomicBoolean();
    private String selected;
    private long generation;
    private boolean pending;

    ChatRouteIndicator(NodeRuntime runtime, ExecutorService worker, AtomicBoolean closed, Label label) {
        this.runtime=runtime;this.worker=worker;this.closed=closed;this.label=label;
    }

    void select(String peer) {
        selected=peer;
        generation++;
        render(null,"Checking…");
        invalidate();
        tick();
    }

    void invalidate() { dirty.set(true); }

    void tick() {
        if(closed.get()||selected==null||pending||!dirty.getAndSet(false))return;
        String peer=selected;
        long expected=generation;
        pending=true;
        try {
            worker.execute(()->{
                ConnectionRoute result;
                try { result=ConnectionRoute.read(runtime,peer); }
                catch(RuntimeException failure){result=null;}
                ConnectionRoute view=result;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                    pending=false;
                    if(!closed.get()&&expected==generation)render(view,"Connection unknown");
                    return false;
                });
            });
        } catch(RejectedExecutionException failure){
            pending=false;
            if(!closed.get())render(null,"Connection unknown");
        }
    }

    private void render(ConnectionRoute view,String fallback){
        if(view!=null){view.apply(label);return;}
        UiUpdates.text(label,fallback);
        UiUpdates.css(label,"success",false);
        UiUpdates.css(label,"warning",false);
        UiUpdates.css(label,"error",false);
        UiUpdates.css(label,"dim-label",true);
        UiUpdates.tooltip(label,fallback);
    }
}
