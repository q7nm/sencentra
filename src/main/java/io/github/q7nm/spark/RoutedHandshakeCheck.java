package io.github.q7nm.spark;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.app.E2ESessionCoordinator;
import io.github.q7nm.spark.app.PacketDispatcher;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.network.ConnectionManager;
import io.github.q7nm.spark.network.TcpClient;
import io.github.q7nm.spark.network.TcpServer;
import io.github.q7nm.spark.peer.PeerAnnouncementService;
import io.github.q7nm.spark.peer.PeerExchangeService;
import io.github.q7nm.spark.peer.PeerManager;
import io.github.q7nm.spark.protocol.FrameCodec;
import io.github.q7nm.spark.routing.RouteDiscoveryService;
import io.github.q7nm.spark.routing.RouteProbeService;
import io.github.q7nm.spark.routing.RoutingTable;
import io.github.q7nm.spark.security.AuthService;
import io.github.q7nm.spark.security.EndToEndHandshakeService;
import io.github.q7nm.spark.security.HelloService;
import io.github.q7nm.spark.security.KeyAgreementService;
import io.github.q7nm.spark.security.KeyConfirmationService;
import io.github.q7nm.spark.security.SessionKeys;
import io.github.q7nm.spark.storage.DatabaseManager;
import io.github.q7nm.spark.storage.PeerStorage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

public class RoutedHandshakeCheck {

        public static void main(String[] args) throws Exception {

                Node a = new Node("A", 45101);
                Node b = new Node("B", 45102);
                Node c = new Node("C", 45103);
                Node d = new Node("D", 45104);

                a.connectTo(b);
                b.connectTo(c);
                c.connectTo(d);

                waitFor("neighbor authentication", () -> a.isConnectedTo(b)
                                && b.isConnectedTo(a)
                                && b.isConnectedTo(c)
                                && c.isConnectedTo(b)
                                && c.isConnectedTo(d)
                                && d.isConnectedTo(c));

                System.out.println("Neighbor authentication: passed");

                a.discovery.discoverRoute(d.id());

                waitFor("route discovery", () -> a.table.findRoute(d.id()).isPresent());

                List<String> expectedPath = List.of(a.id(), b.id(), c.id(), d.id());

                if (!a.table.findRoute(d.id()).orElseThrow().path().equals(expectedPath)) {
                        throw new IllegalStateException("Unexpected route path");
                }

                System.out.println("Route discovery A -> B -> C -> D: passed");

                a.coordinator.establishSession(d.id()).get(10, TimeUnit.SECONDS);

                System.out.println("Routed end-to-end handshake: passed");

                SessionKeys keysA = a.coordinator.findSession(d.id()).orElseThrow();
                SessionKeys keysD = d.coordinator.findSession(a.id()).orElseThrow();

                if (!Arrays.equals(keysA.sendKey(), keysD.receiveKey())
                                || !Arrays.equals(keysA.receiveKey(), keysD.sendKey())) {
                        throw new IllegalStateException("Session keys do not match");
                }

                System.out.println("Directional key agreement: passed");

                for (Node relay : List.of(b, c)) {
                        if (relay.coordinator.findSession(a.id()).isPresent()
                                        || relay.coordinator.findSession(d.id()).isPresent()) {
                                throw new IllegalStateException("Relay obtained a session");
                        }
                }

                System.out.println("Relays hold no session keys: passed");
                System.out.println("Routed handshake check passed");

                a.close();
                b.close();
                c.close();
                d.close();

                System.exit(0);
        }

        private static void waitFor(String name, BooleanSupplier condition)
                        throws InterruptedException {

                long deadline = System.currentTimeMillis() + 10_000;

                while (!condition.getAsBoolean()) {
                        if (System.currentTimeMillis() > deadline) {
                                throw new IllegalStateException("Timeout: " + name);
                        }

                        Thread.sleep(50);
                }
        }

        private static NodeIdentity createIdentity() throws Exception {
                KeyPair keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();

                byte[] hash = MessageDigest.getInstance("SHA-256")
                                .digest(keyPair.getPublic().getEncoded());

                return new NodeIdentity(HexFormat.of().formatHex(hash), keyPair);
        }

        private static final class Node {

                private final int port;
                private final NodeIdentity identity;
                private final PeerManager peerManager;
                private final RoutingTable table;
                private final RouteDiscoveryService discovery;
                private final E2ESessionCoordinator coordinator;
                private final TcpServer server;
                private final TcpClient client;

                @SuppressWarnings("deprecation")
                private Node(String name, int port) throws Exception {
                        this.port = port;
                        this.identity = createIdentity();

                        ObjectMapper mapper = new ObjectMapper();
                        FrameCodec codec = new FrameCodec();

                        Path dbFile = Files.createTempFile("spark-check-" + name + "-", ".db");
                        dbFile.toFile().deleteOnExit();

                        DatabaseManager database = new DatabaseManager(dbFile);
                        database.initialize();

                        PeerStorage storage = new PeerStorage(database);

                        this.peerManager = new PeerManager(new ConnectionManager());
                        this.table = new RoutingTable(identity.nodeId());

                        this.discovery = new RouteDiscoveryService(
                                        identity.nodeId(), peerManager, table, mapper);

                        RouteProbeService probe = new RouteProbeService(
                                        identity.nodeId(), peerManager, table, mapper);

                        PeerAnnouncementService announcement = new PeerAnnouncementService(
                                        identity, storage, "127.0.0.1", port, name);

                        PeerExchangeService exchange = new PeerExchangeService(
                                        identity, announcement, mapper);

                        PacketDispatcher dispatcher = new PacketDispatcher(
                                        identity,
                                        new HelloService(),
                                        new AuthService(),
                                        peerManager,
                                        table,
                                        storage,
                                        exchange,
                                        discovery,
                                        probe,
                                        mapper);

                        EndToEndHandshakeService handshake = new EndToEndHandshakeService(
                                        identity,
                                        new HelloService(),
                                        new AuthService(),
                                        new KeyAgreementService(),
                                        new KeyConfirmationService());

                        this.coordinator = new E2ESessionCoordinator(
                                        identity,
                                        handshake,
                                        dispatcher.getDataRoutingService(),
                                        mapper);

                        dispatcher.setLocalDeliveryHandler(coordinator::handleDelivered);

                        this.server = new TcpServer(
                                        port,
                                        codec,
                                        packet -> {
                                        },
                                        error -> System.err.println("[" + name + "] " + error),
                                        dispatcher::attach);

                        this.client = new TcpClient(
                                        codec,
                                        packet -> {
                                        },
                                        error -> System.err.println("[" + name + "] " + error),
                                        dispatcher::attach,
                                        3000);

                        server.start();
                }

                private String id() {
                        return identity.nodeId();
                }

                private void connectTo(Node other) throws Exception {
                        client.connect("127.0.0.1", other.port);
                }

                private boolean isConnectedTo(Node other) {
                        return peerManager.isConnected(other.id());
                }

                private void close() {
                        server.close();
                        peerManager.closeAll();
                }
        }
}