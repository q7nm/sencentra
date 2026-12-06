package io.github.q7nm.sencentra.routing;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class RouteValidationCheck {

    private static void rejected(String message, Runnable action) {
        try {
            action.run();
            throw new AssertionError("Invalid route accepted: " + message);
        } catch (IllegalArgumentException expected) {
            if (!message.equals(expected.getMessage()))
                throw new AssertionError("Route rejection changed: " + expected.getMessage(), expected);
        }
    }

    public static void main(String[] args) {
        var path = new ArrayList<String>();
        for (int i = 0; i < 33; i++)
            path.add("node-" + i);
        Route.requireForwardPath(path, "node-32");
        Route.requireForwardPath(List.of("origin", "destination"), "destination");
        path.add("node-33");
        rejected("Invalid route path", () -> Route.requireForwardPath(path, "node-33"));
        new Route("node-33", "node-1", path, 33, 0, 1);
        rejected("Invalid route path", () -> Route.requireForwardPath(null, "destination"));
        rejected("Invalid route path", () -> Route.requireForwardPath(List.of(), "destination"));
        rejected("Invalid route path", () -> Route.requireForwardPath(List.of("destination"), "destination"));
        rejected("Route contains invalid node ID",
                () -> Route.requireForwardPath(List.of("origin", " ", "destination"), "destination"));
        rejected("Route contains invalid node ID",
                () -> Route.requireForwardPath(Arrays.asList("origin", null, "destination"), "destination"));
        rejected("Route contains a loop",
                () -> Route.requireForwardPath(List.of("origin", "origin", "destination"), "destination"));
        rejected("Invalid route destination",
                () -> Route.requireForwardPath(List.of("origin", "other"), "destination"));
        rejected("Route contains a loop",
                () -> new Route("destination", "origin", List.of("origin", "origin", "destination"), 2, 0, 1));
        System.out.println("Sencentra complete route path validation checks passed");
    }
}
