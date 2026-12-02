package io.github.q7nm.spark.gui.widgets;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.routing.Route;
import org.gnome.gtk.Label;

import java.util.List;

/** Local observation, not a proof of end-to-end availability or a message trace. */
public record ConnectionRoute(Kind kind, List<String> path) {
    public enum Kind { DIRECT, RELAYED, NONE }

    public ConnectionRoute {
        path=List.copyOf(path);
    }

    public static ConnectionRoute read(NodeRuntime runtime,String peer){
        if(runtime.isConnected(peer))
            return new ConnectionRoute(Kind.DIRECT,List.of(runtime.getNodeId(),peer));
        Route route=runtime.getChatService().findRoute(peer).orElse(null);
        if(route==null)return new ConnectionRoute(Kind.NONE,List.of());
        List<String> nodes=route.path();
        boolean reachable=nodes.size()>2&&runtime.isConnected(nodes.get(1));
        return new ConnectionRoute(reachable?Kind.RELAYED:Kind.NONE,nodes);
    }

    public String caption(){
        return switch(kind){
            case DIRECT -> "Direct connection";
            case RELAYED -> "Relayed connection";
            case NONE -> "No connection";
        };
    }

    public String explanation(){
        return switch(kind){
            case DIRECT -> "An authenticated direct link is available.";
            case RELAYED -> "Preferred known route; the first hop is connected. The complete path may change.";
            case NONE -> path.isEmpty()?"No known route. Offline delivery may still be possible."
                    :"Cached route; its first hop is unavailable. Offline delivery may still be possible.";
        };
    }

    public void apply(Label label){
        UiUpdates.text(label,caption());
        UiUpdates.css(label,"dim-label",false);
        UiUpdates.css(label,"success",kind==Kind.DIRECT);
        UiUpdates.css(label,"warning",kind==Kind.RELAYED);
        UiUpdates.css(label,"error",kind==Kind.NONE);
        UiUpdates.tooltip(label,explanation());
    }
}
