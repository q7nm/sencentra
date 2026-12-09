package io.github.q7nm.sencentra.cli;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.network.discovery.NetworkAddresses;
import io.github.q7nm.sencentra.peer.PeerInfo;
import io.github.q7nm.sencentra.routing.RelayPolicy;
import io.github.q7nm.sencentra.routing.Route;

final class NetworkCommands {

    private final NodeRuntime runtime;

    NetworkCommands(NodeRuntime runtime) {
        this.runtime = runtime;
    }

    void manageLan(String[] parts) throws Exception {
        if (parts.length > 2)
            throw new IllegalArgumentException("Usage: lan [on|off]");
        if (parts.length == 2) {
            switch (parts[1].toLowerCase(Locale.ROOT)) {
                case "on" -> runtime.setLanDiscoveryEnabled(true);
                case "off" -> runtime.setLanDiscoveryEnabled(false);
                default -> throw new IllegalArgumentException("Usage: lan [on|off]");
            }
        }

        System.out.println(tr("LAN discovery: ") + (runtime.isLanDiscoveryRunning() ? "RUNNING"
                : runtime.isLanDiscoveryEnabled() ? "UNAVAILABLE" : "DISABLED"));
        System.out.println(tr("UDP multicast port: ") + NetworkLimits.DEFAULT_PORT);
        var peers = runtime.getLanPeers();
        for (var peer : peers) {
            String state = runtime.isConnected(peer.nodeId()) ? "CONNECTED" : "ANNOUNCED";
            System.out
                    .println(state + "  " + peer.nodeId() + "  " + NetworkAddresses.endpoint(peer.host(), peer.port()));
        }
        if (peers.isEmpty())
            System.out.println(ConsoleColors.gray(tr("No current LAN announcements.")));
    }

    void manageTextRelay(String[] parts) throws Exception {
        var old = runtime.getTextRelayPolicy();
        if (parts.length > 2)
            throw new IllegalArgumentException("Invalid relay policy command");
        if (parts.length == 2) {
            var next = switch (parts[0]) {
                case "text-relay" -> {
                    if (!parts[1].equals("on") && !parts[1].equals("off"))
                        throw new IllegalArgumentException("Expected on or off");
                    yield new RelayPolicy.TextPolicy(parts[1].equals("on"), old.contactsOnly(), old.bytesPerSecond());
                }
                case "relay-scope" -> {
                    if (!parts[1].equals("all") && !parts[1].equals("contacts"))
                        throw new IllegalArgumentException("Expected all or contacts");
                    yield new RelayPolicy.TextPolicy(old.enabled(), parts[1].equals("contacts"), old.bytesPerSecond());
                }
                case "traffic-limit" -> new RelayPolicy.TextPolicy(old.enabled(), old.contactsOnly(),
                        Math.multiplyExact(Long.parseLong(parts[1]), 1024L));
                default -> throw new IllegalArgumentException("Unknown relay setting");
            };
            runtime.setTextRelayPolicy(next);
        }
        var p = runtime.getTextRelayPolicy();
        System.out.println(
                tr("Text relay: ") + (p.enabled() ? "on" : "off") + tr(" scope=") + (p.contactsOnly() ? tr("contacts") : tr("all"))
                        + tr(" rate=") + (p.bytesPerSecond() == 0 ? tr("unlimited") : p.bytesPerSecond() / 1024 + tr(" KiB/s")));
    }

    void manageAvoidedRelays(String[] parts) throws Exception {
        if (parts[0].equals("relay-avoided")) {
            if (parts.length != 1)
                throw new IllegalArgumentException("Usage: relay-avoided");
            runtime.getAvoidedRelays().stream().sorted().forEach(System.out::println);
        } else {
            if (parts.length != 2)
                throw new IllegalArgumentException("Usage: " + parts[0] + " <nodeId>");
            runtime.setAvoidedRelay(parts[1], parts[0].equals("relay-avoid"));
        }
        System.out.println(tr("Excluded intermediaries: ") + runtime.getAvoidedRelays().size());
    }

    void manageFileRate(String[] parts) throws SQLException {
        if (parts.length > 2)
            throw new IllegalArgumentException("Expected rate in KiB/s (1024..16384)");
        boolean forwarding = parts[0].equals("relay-rate");
        if (parts.length == 2) {
            long bytes = Math.multiplyExact(Long.parseLong(parts[1]), 1024L);
            if (forwarding)
                runtime.setFileRelayBytesPerSecond(bytes);
            else
                runtime.setRelaySendBytesPerSecond(bytes);
        }
        long rate = forwarding ? runtime.getFileRelayBytesPerSecond() : runtime.getRelaySendBytesPerSecond();
        System.out.println(
                (forwarding ? tr("File relay per-peer rate: ") : tr("Relayed file send rate: ")) + rate / 1024 + tr(" KiB/s"));
    }

    void manageRelayLimit(String[] parts) throws Exception {
        if (parts.length > 2) {
            throw new IllegalArgumentException("Usage: relay-limit [MiB]");
        }
        if (parts.length == 2) {
            long mib = Long.parseLong(parts[1]);
            if (mib < 0 || mib > 1_048_576) {
                throw new IllegalArgumentException("Invalid relay file limit in MiB");
            }
            runtime.setMaxRelayFileBytes(mib * 1024 * 1024);
        }
        System.out.println(
                tr("Configured maximum relay file size: ") + runtime.getMaxRelayFileBytes() / (1024 * 1024) + tr(" MiB"));
        System.out.println(tr("This limit applies to files forwarded through this node, not direct transfers."));
    }

    void connect(String[] parts) throws IOException {
        if (parts.length < 2) {
            throw new IllegalArgumentException("Usage: connect <host> [port]");
        }

        int port = parts.length == 3 ? Integer.parseInt(parts[2]) : NetworkLimits.DEFAULT_PORT;
        runtime.connect(parts[1], port);

        System.out.println(ConsoleColors.green(tr("Connection started.")) + tr(" Waiting for peer authentication."));
    }

    void disconnect(String[] parts) throws Exception {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: disconnect <nodeId>");
        }

        runtime.disconnect(parts[1]);
        System.out.println(ConsoleColors.green(tr("Peer disconnected. Automatic reconnect disabled.")));
    }

    void printNeighbors() {
        var neighbors = runtime.getNeighbors();
        System.out.println(ConsoleColors.bold(tr("Automatic reconnect neighbors")));

        for (var neighbor : neighbors) {
            String status = runtime.isConnected(neighbor.nodeId()) ? ConsoleColors.green("CONNECTED")
                    : ConsoleColors.gray("WAITING");
            System.out.println(status + "  " + ConsoleColors.cyan(neighbor.nodeId()));
            System.out.println("           " + ConsoleColors.gray(neighbor.host() + ":" + neighbor.port()));
        }

        if (neighbors.isEmpty()) {
            System.out.println(ConsoleColors.gray(tr("No remembered neighbors.")));
        }
    }

    void discover(String[] parts) throws IOException {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: discover <nodeId>");
        }

        String requestId = runtime.discoverRoute(parts[1]);
        System.out.println(ConsoleColors.green(tr("Route discovery started.")) + tr(" Request ID: ") + requestId);
    }

    void probe(String[] parts) throws Exception {
        if (parts.length < 2) {
            throw new IllegalArgumentException("Usage: probe <nodeId> [rank]");
        }

        int rank = parts.length == 3 ? Integer.parseInt(parts[2]) : 1;
        boolean reachable = runtime.probeRoute(parts[1], rank).get(6, TimeUnit.SECONDS);

        System.out.println(
                reachable ? ConsoleColors.green(tr("Route is reachable.")) : ConsoleColors.red(tr("Route is not reachable.")));
    }

    void printStatus() throws Exception {
        System.out.println(ConsoleColors.bold(tr("Node status")));
        System.out.println(tr("Node ID: ") + ConsoleColors.cyan(runtime.getNodeId()));
        System.out.println(tr("Listening: ") + runtime.getBindHost() + tr(" (TCP ") + runtime.getPort() + ")");
        System.out.println(tr("Advertised addresses: ") + runtime.getAdvertisedHost());
        System.out.println(tr("Connected peers: ") + runtime.getConnectedPeerCount());
        System.out.println(tr("Known peers: ") + runtime.getKnownPeerCount());
        System.out.println(tr("Known routes: ") + runtime.getRouteCount());
    }

    void printPeers() throws Exception {
        List<PeerInfo> peers = runtime.getKnownPeers();

        if (peers.isEmpty()) {
            System.out.println(ConsoleColors.gray(tr("No known peers.")));
            return;
        }

        System.out.println(ConsoleColors.bold(tr("Known peers")));

        for (PeerInfo peer : peers) {
            String status = runtime.isConnected(peer.nodeId()) ? ConsoleColors.green("ONLINE")
                    : ConsoleColors.gray("OFFLINE");

            String name = runtime.getPeerLabel(peer.nodeId());

            if (name.equals(peer.nodeId())) {
                System.out.println(status + "  " + ConsoleColors.cyan(peer.nodeId()));
            } else {
                System.out.println(status + "  " + ConsoleColors.bold(name));
                System.out.println("         " + ConsoleColors.gray(peer.nodeId()));
            }
        }
    }

    void printStatistics() {
        var stats = runtime.getNetworkStatistics();
        System.out.println(ConsoleColors.bold(tr("Network statistics (since startup)")));
        System.out.println(tr("Uptime: ") + stats.uptimeSeconds() + " s");
        System.out.println(tr("Connected peers: ") + runtime.getConnectedPeerCount());
        System.out.println(tr("Sent: ") + stats.sentFrames() + tr(" frames, ") + stats.sentBytes() + tr(" bytes"));
        System.out.println(tr("Received: ") + stats.receivedFrames() + tr(" frames, ") + stats.receivedBytes() + tr(" bytes"));
        System.out.println(tr("Rejected frames: ") + stats.rejectedFrames());
        System.out.println(tr("Rate-limited control packets: ") + stats.rejectedControlPackets());
        System.out.println(tr("Invalid decoded packets: ") + stats.invalidPackets());
        System.out.println(
                tr("Originated routed packets: ") + stats.originatedPackets() + ", " + stats.originatedBytes() + tr(" bytes"));
        System.out
                .println(tr("Relayed routed packets: ") + stats.relayedPackets() + ", " + stats.relayedBytes() + tr(" bytes"));
        System.out.println(tr("Locally processed routed packets: ") + stats.deliveredPackets());
        System.out.println(tr("Failed forwarding attempts: ") + stats.failedForwardings());
        System.out.println(
                tr("Route probes: ") + stats.successfulProbes() + tr(" successful, ") + stats.failedProbes() + tr(" failed"));
    }

    void printRoutes() {
        List<Route> routes = runtime.getRoutes();

        if (routes.isEmpty()) {
            System.out.println(ConsoleColors.gray(tr("No routes found.")));
            return;
        }

        System.out.println(ConsoleColors.bold(tr("Known routes")));

        String previousDestination = null;
        int rank = 0;
        for (Route route : routes) {
            if (!route.destinationId().equals(previousDestination)) {
                previousDestination = route.destinationId();
                rank = 1;
            } else {
                rank++;
            }
            String quality = runtime.getRouteMetrics(route.path())
                    .map(metrics -> String.format(Locale.ROOT, "  rtt=%s  probes=%d/%d",
                            Double.isNaN(metrics.smoothedRttMillis()) ? "n/a"
                                    : String.format(Locale.ROOT, "%.1f ms", metrics.smoothedRttMillis()),
                            metrics.successes(), metrics.successes() + metrics.failures()))
                    .orElse("  rtt=n/a");
            System.out.println(ConsoleColors.cyan(route.destinationId())
                    + (rank == 1 ? "  [PRIMARY]" : "  [BACKUP " + (rank - 1) + "]") + tr("  hops=") + route.hopCount()
                    + String.format(Locale.ROOT, "  cost=%.1f", runtime.getRouteScore(route)) + quality + "  "
                    + ConsoleColors.green(String.join(" -> ", route.path())));
        }
    }
}
