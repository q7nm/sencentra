package io.github.q7nm.spark;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.security.E2ESessionCoordinator;
import io.github.q7nm.spark.protocol.PacketDispatcher;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.app.ChatService;
import io.github.q7nm.spark.messaging.Message;
import io.github.q7nm.spark.messaging.MessagingService;
import io.github.q7nm.spark.messaging.ReceivedMessage;
import io.github.q7nm.spark.network.ConnectionManager;
import io.github.q7nm.spark.network.TcpClient;
import io.github.q7nm.spark.network.TcpServer;
import io.github.q7nm.spark.peer.PeerAnnouncementService;
import io.github.q7nm.spark.peer.PeerExchangeService;
import io.github.q7nm.spark.peer.PeerManager;
import io.github.q7nm.spark.protocol.FrameCodec;
import io.github.q7nm.spark.routing.Route;
import io.github.q7nm.spark.routing.RouteDiscoveryService;
import io.github.q7nm.spark.routing.RouteProbeService;
import io.github.q7nm.spark.routing.RoutingTable;
import io.github.q7nm.spark.security.AuthService;
import io.github.q7nm.spark.security.EndToEndHandshakeService;
import io.github.q7nm.spark.security.EncryptionService;
import io.github.q7nm.spark.security.MessageSignatureService;
import io.github.q7nm.spark.security.HelloService;
import io.github.q7nm.spark.security.KeyAgreementService;
import io.github.q7nm.spark.security.KeyConfirmationService;
import io.github.q7nm.spark.security.SessionKeys;
import io.github.q7nm.spark.storage.DatabaseManager;
import io.github.q7nm.spark.storage.MessageStorage;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

public class RoutedHandshakeCheck {

    public static void main(String[] args) throws Exception {
        Node[] nodes = new Node[4];

        try {
            nodes[0] = new Node("A", 45101);
            nodes[1] = new Node("B", 45102);
            nodes[2] = new Node("C", 45103);
            nodes[3] = new Node("D", 45104);

            Node a = nodes[0];
            Node b = nodes[1];
            Node c = nodes[2];
            Node d = nodes[3];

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

            CountDownLatch messageReceived = new CountDownLatch(1);
            CountDownLatch messageDelivered = new CountDownLatch(1);
            AtomicReference<ReceivedMessage> receivedMessage = new AtomicReference<>();

            d.chatService.setMessageHandler(message -> {
                receivedMessage.set(message);
                messageReceived.countDown();
            });

            a.chatService.setDeliveryHandler(messageId -> messageDelivered.countDown());

            String messageId = a.chatService.sendMessage(
                    d.id(),
                    "Hello through SPARK").get(30, TimeUnit.SECONDS);

            if (!messageReceived.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Message was not received");
            }

            if (!messageDelivered.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Delivery acknowledgement was not received");
            }

            ReceivedMessage received = receivedMessage.get();

            if (received == null || !"Hello through SPARK".equals(received.text())) {
                throw new IllegalStateException("Received message content is incorrect");
            }

            List<String> expectedPath = List.of(a.id(), b.id(), c.id(), d.id());
            Route discoveredRoute = a.table.findRoute(d.id()).orElseThrow();

            if (!discoveredRoute.path().equals(expectedPath)) {
                throw new IllegalStateException("Unexpected route path: " + discoveredRoute.path());
            }

            System.out.println("Automatic route discovery: passed");
            System.out.println("Automatic end-to-end handshake: passed");
            System.out.println("Encrypted message delivery A -> B -> C -> D: passed");

            Message sentMessage = a.messageStorage.findMessageById(messageId).orElseThrow();
            Message receivedStoredMessage = d.messageStorage.findMessageById(messageId).orElseThrow();

            if (!"DELIVERED".equals(sentMessage.status())) {
                throw new IllegalStateException("Sender message status was not updated");
            }

            if (!"RECEIVED".equals(receivedStoredMessage.status())) {
                throw new IllegalStateException("Receiver message was not stored");
            }

            System.out.println("Signed delivery acknowledgement: passed");
            System.out.println("Message storage: passed");

            List<ConversationMessage> senderHistory =
                    a.chatService.getConversationHistory(d.id(), 20);
            List<ConversationMessage> receiverHistory =
                    d.chatService.getConversationHistory(a.id(), 20);

            ConversationMessage senderCopy = senderHistory.stream()
                    .filter(item -> item.messageId().equals(messageId))
                    .findFirst()
                    .orElseThrow();

            ConversationMessage receiverCopy = receiverHistory.stream()
                    .filter(item -> item.messageId().equals(messageId))
                    .findFirst()
                    .orElseThrow();

            if (!"Hello through SPARK".equals(senderCopy.text())
                    || !senderCopy.outgoing()
                    || !"Hello through SPARK".equals(receiverCopy.text())
                    || receiverCopy.outgoing()) {
                throw new IllegalStateException("Local encrypted history is incorrect");
            }

            System.out.println("Encrypted local conversation history: passed");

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
            System.out.println("Routed messaging integration check passed");

        } finally {
            for (int i = nodes.length - 1; i >= 0; i--) {
                if (nodes[i] != null) {
                    nodes[i].close();
                }
            }
        }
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
        private final MessageStorage messageStorage;
        private final ChatService chatService;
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
            this.messageStorage = new MessageStorage(database);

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

            MessagingService messaging = new MessagingService(
                    identity,
                    coordinator::findSession,
                    dispatcher.getDataRoutingService(),
                    storage,
                    messageStorage,
                    new EncryptionService(),
                    new MessageSignatureService(),
                    mapper);

            coordinator.setDataHandler(messaging::handleDelivered);
            dispatcher.setLocalDeliveryHandler(coordinator::handleDelivered);

            this.chatService = new ChatService(
                    discovery,
                    table,
                    probe,
                    coordinator,
                    messaging);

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
