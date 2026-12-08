package io.github.q7nm.sencentra.routing;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;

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

    private static void checkPreferredRoute() throws IOException {
        String origin = "a".repeat(64), peer = "b".repeat(64), relay = "c".repeat(64);
        long now = System.currentTimeMillis();
        var direct = new Route(peer, peer, List.of(origin, peer), 1, now, now + 60_000);
        var alternate = new Route(peer, relay, List.of(origin, relay, peer), 2, now, now + 60_000);
        var statistics = new NetworkStatistics();
        statistics.recordProbe(direct.path(), true, TimeUnit.MILLISECONDS.toNanos(200));
        statistics.recordProbe(alternate.path(), true, TimeUnit.MILLISECONDS.toNanos(1));
        var table = new RoutingTable(origin, statistics);
        table.addRoute(direct);
        table.addRoute(alternate);
        require(table.findRoutes(peer).equals(List.of(alternate, direct)), "Expected relay ranked first");

        var attempts = new ArrayList<List<String>>();
        try (var connections = new ConnectionManager()) {
            var peers = new PeerManager(connections, origin) {

                @Override
                public boolean isConnected(String peerId) {
                    return true;
                }
            };
            var routing = new DataRoutingService(origin, peers, table, _ -> {
            }, statistics) {

                @Override
                public void sendAlongPath(Packet packet, List<String> path) throws IOException {
                    attempts.add(path);
                    if (path.equals(direct.path()) && attempts.size() > 2)
                        throw new IOException("Direct write failed");
                }
            };
            var packet = new Packet(PacketType.DATA, origin, peer, "data", 0, List.of(), 0,
                    JsonDecoding.createMapper().createObjectNode());

            routing.sendRoutedPacket(packet);
            routing.sendRoutedPacket(packet, direct);
            routing.sendRoutedPacket(packet, direct);
            require(attempts.equals(List.of(alternate.path(), direct.path(), direct.path(), alternate.path())),
                    "Verified direct route must precede the relay and allow fallback");
            require(table.findRoutes(peer).equals(List.of(alternate)), "Failed route was kept");
        }
    }

    private static void require(boolean condition, String reason) {
        if (!condition)
            throw new AssertionError(reason);
    }

    public static void main(String[] args) throws IOException {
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
        checkPreferredRoute();
        System.out.println("Sencentra route path validation and preferred route checks passed");
    }
}
