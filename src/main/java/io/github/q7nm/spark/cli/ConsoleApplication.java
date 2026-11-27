package io.github.q7nm.spark.cli;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.model.PeerInfo;
import io.github.q7nm.spark.routing.Route;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

public final class ConsoleApplication {

    private final NodeRuntime runtime;
    private final BufferedReader input;

    public ConsoleApplication(NodeRuntime runtime, BufferedReader input) {
        if (runtime == null || input == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }

        this.runtime = runtime;
        this.input = input;
    }

    public void run() throws IOException {
        while (true) {
            System.out.print("spark> ");
            System.out.flush();

            String line = input.readLine();

            if (line == null || !execute(line)) {
                break;
            }
        }

        System.out.println("Stopping SPARK...");
    }

    private boolean execute(String line) {
        if (line == null || line.isBlank()) {
            return true;
        }

        String[] parts = line.trim().split("\\s+", 3);
        String command = parts[0].toLowerCase(Locale.ROOT);

        try {
            switch (command) {
                case "help" -> printHelp();
                case "status" -> printStatus();
                case "peers" -> printPeers();
                case "routes" -> printRoutes();
                case "connect" -> connect(parts);
                case "disconnect" -> disconnect(parts);
                case "discover" -> discover(parts);
                case "probe" -> probe(parts);
                case "quit", "exit" -> {
                    return false;
                }
                default -> System.out.println("Unknown command. Type 'help'.");
            }
        } catch (Exception exception) {
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }

            System.out.println("Error: " + rootMessage(exception));
        }

        return true;
    }

    private void connect(String[] parts) throws IOException {
        if (parts.length != 3) {
            throw new IllegalArgumentException("Usage: connect <host> <port>");
        }

        int port = Integer.parseInt(parts[2]);
        runtime.connect(parts[1], port);

        System.out.println("Connection started. Waiting for peer authentication.");
    }

    private void disconnect(String[] parts) {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: disconnect <nodeId>");
        }

        if (!runtime.isConnected(parts[1])) {
            System.out.println("Peer is not connected.");
            return;
        }

        runtime.disconnect(parts[1]);
        System.out.println("Peer disconnected.");
    }

    private void discover(String[] parts) throws IOException {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: discover <nodeId>");
        }

        String requestId = runtime.discoverRoute(parts[1]);
        System.out.println("Route discovery started. Request ID: " + requestId);
    }

    private void probe(String[] parts) throws Exception {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: probe <nodeId>");
        }

        boolean reachable = runtime.probeRoute(parts[1]).get(6, TimeUnit.SECONDS);

        System.out.println(reachable
                ? "Route is reachable."
                : "Route is not reachable.");
    }

    private void printStatus() throws Exception {
        System.out.println("Node ID: " + runtime.getNodeId());
        System.out.println("Listening: " + runtime.getAdvertisedHost()
                + ":" + runtime.getPort());
        System.out.println("Connected peers: " + runtime.getConnectedPeerCount());
        System.out.println("Known peers: " + runtime.getKnownPeerCount());
        System.out.println("Known routes: " + runtime.getRouteCount());
    }

    private void printPeers() throws Exception {
        List<PeerInfo> peers = runtime.getKnownPeers();

        if (peers.isEmpty()) {
            System.out.println("No known peers.");
            return;
        }

        for (PeerInfo peer : peers) {
            String status = runtime.isConnected(peer.nodeId())
                    ? "ONLINE"
                    : "OFFLINE";

            String name = peer.displayName() == null
                    ? "-"
                    : peer.displayName();

            System.out.println(status + "  " + peer.nodeId() + "  " + name);
        }
    }

    private void printRoutes() {
        List<Route> routes = runtime.getRoutes();

        if (routes.isEmpty()) {
            System.out.println("No routes found.");
            return;
        }

        for (Route route : routes) {
            System.out.println(
                    route.destinationId()
                            + "  hops=" + route.hopCount()
                            + "  " + String.join(" -> ", route.path()));
        }
    }

    private void printHelp() {
        System.out.println("Available commands:");
        System.out.println("  help                       Show this help");
        System.out.println("  status                     Show node status");
        System.out.println("  peers                      Show known peers");
        System.out.println("  connect <host> <port>      Connect to a peer");
        System.out.println("  disconnect <nodeId>        Disconnect from a peer");
        System.out.println("  routes                     Show known routes");
        System.out.println("  discover <nodeId>          Discover a route");
        System.out.println("  probe <nodeId>             Check a known route");
        System.out.println("  quit                       Stop SPARK");
    }

    private String rootMessage(Throwable error) {
        Throwable current = error;

        while (current.getCause() != null) {
            current = current.getCause();
        }

        return current.getMessage() == null
                ? current.getClass().getSimpleName()
                : current.getMessage();
    }
}
