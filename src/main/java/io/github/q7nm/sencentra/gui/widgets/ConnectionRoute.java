package io.github.q7nm.sencentra.gui.widgets;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.routing.Route;
import org.gnome.gtk.Label;
import org.gnome.gtk.Widget;

import java.util.List;

/**
 * Local observation, not a proof of end-to-end availability or a message trace.
 */
public record ConnectionRoute(Kind kind, List<String> path) {
    public enum Kind {
        DIRECT, RELAYED, NONE, UNKNOWN
    }

    public ConnectionRoute {
        path = List.copyOf(path);
    }

    public static ConnectionRoute read(NodeRuntime runtime, String peer) {
        if (runtime.isConnected(peer))
            return new ConnectionRoute(Kind.DIRECT, List.of(runtime.getNodeId(), peer));
        Route route = runtime.getChatService().findRoute(peer).orElse(null);
        if (route == null)
            return new ConnectionRoute(Kind.NONE, List.of());
        List<String> nodes = route.path();
        boolean reachable = nodes.size() > 2 && runtime.isConnected(nodes.get(1));
        return new ConnectionRoute(reachable ? Kind.RELAYED : Kind.NONE, nodes);
    }

    public String caption() {
        return switch (kind) {
            case DIRECT -> "Direct connection";
            case RELAYED -> "Relayed connection";
            case NONE -> "No connection";
            case UNKNOWN -> "Connection unknown";
        };
    }

    public String explanation() {
        return switch (kind) {
            case DIRECT -> "An authenticated direct link is available.";
            case RELAYED -> "Preferred known route; the first hop is connected. The complete path may change.";
            case UNKNOWN -> "Connection information unavailable.";
            case NONE -> path.isEmpty() ? "No known route. Offline delivery may still be possible."
                    : "Cached route; its first hop is unavailable. Offline delivery may still be possible.";
        };
    }

    public static void applyUnknown(Label label, String text) {
        UiUpdates.text(label, text);
        UiUpdates.css(label, "success", false);
        UiUpdates.css(label, "warning", false);
        UiUpdates.css(label, "error", false);
        UiUpdates.css(label, "dim-label", true);
        UiUpdates.tooltip(label, text);
    }

    public void apply(Label label) {
        UiUpdates.text(label, caption());
        applyStyle(label);
        UiUpdates.tooltip(label, explanation());
    }

    public void applyStyle(Widget widget) {
        UiUpdates.css(widget, "dim-label", kind == Kind.UNKNOWN);
        UiUpdates.css(widget, "success", kind == Kind.DIRECT);
        UiUpdates.css(widget, "warning", kind == Kind.RELAYED);
        UiUpdates.css(widget, "error", kind == Kind.NONE);
    }
}
