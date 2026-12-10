package io.github.q7nm.sencentra.security.session;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.crypto.AEADBadTagException;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.handshake.E2EAuthPayload;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.routing.RoutingTable;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;

@Tag("component")
@Tag("core-hardening")
@Timeout(180)
final class SessionCollisionTest {

    private static final EncryptionService CRYPTO = new EncryptionService();
    private static final byte[] TEXT = { 1, 2, 3 };

    private static NodeIdentity identity() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return new NodeIdentity(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pair.getPublic().getEncoded())),
                pair);
    }

    private static EndToEndHandshakeService service(NodeIdentity identity, Path path) throws Exception {
        var database = new DatabaseManager(path);
        database.initializeRuntime();
        return new EndToEndHandshakeService(identity, new HelloService(), new AuthService(), new KeyAgreementService(),
                new KeyConfirmationService(), new PeerStorage(database));
    }

    private static byte[] encrypt(EndToEndHandshakeService source, NodeIdentity from, NodeIdentity to, String id)
            throws Exception {
        try (var keys = source.findSession(to.nodeId()).orElseThrow()) {
            return CRYPTO.encrypt(keys, id, from.nodeId(), to.nodeId(), TEXT);
        }
    }

    private static void receive(EndToEndHandshakeService target, NodeIdentity from, NodeIdentity to, String id,
            byte[] encrypted) throws Exception {
        try (var keys = target.findReceiveKeys(from.nodeId()).orElseThrow()) {
            assertTrue(Arrays.equals(TEXT, CRYPTO.decrypt(keys, id, from.nodeId(), to.nodeId(), encrypted)),
                    "Unexpected plaintext: " + id);
        }
    }

    private static void exchange(EndToEndHandshakeService a, EndToEndHandshakeService b, NodeIdentity low,
            NodeIdentity high) throws Exception {
        receive(b, low, high, "a-b", encrypt(a, low, high, "a-b"));
        receive(a, high, low, "b-a", encrypt(b, high, low, "b-a"));
        try (var first = a.findSession(high.nodeId()).orElseThrow();
                var second = b.findSession(low.nodeId()).orElseThrow()) {
            assertTrue(Arrays.equals(first.sendKey(), second.receiveKey())
                    && Arrays.equals(second.sendKey(), first.receiveKey()), "Active session did not converge");
        }
    }

    private static void checkCrossed(EndToEndHandshakeService a, EndToEndHandshakeService b, NodeIdentity low,
            NodeIdentity high, boolean replyFirst) throws Exception {
        var loser = b.beginHandshake(low.nodeId());
        @Nullable
        E2EAuthPayload lateAuth = null;
        if (replyFirst) {
            var reply = a.processHello(loser.handshakeId(), high.nodeId(), loser.localSession().payload());
            lateAuth = b.processHelloReply(loser.handshakeId(), reply);
        }
        var winner = a.beginHandshake(high.nodeId());
        if (!replyFirst) {
            try {
                a.processHello(loser.handshakeId(), high.nodeId(), loser.localSession().payload());
                throw new AssertionError("Crossed lower-priority HELLO was accepted");
            } catch (EndToEndHandshakeService.SupersededHandshakeException expected) {
            }
        }
        var reply = b.processHello(winner.handshakeId(), low.nodeId(), winner.localSession().payload());
        var auth = a.processHelloReply(winner.handshakeId(), reply);
        if (lateAuth != null) {
            try {
                a.processAuth(loser.handshakeId(), lateAuth);
                throw new AssertionError("Superseded responder installed a key");
            } catch (EndToEndHandshakeService.SupersededHandshakeException expected) {
            }
        }
        byte[] invalid = auth.keyConfirmation();
        invalid[0] ^= 1;
        try {
            b.processAuth(winner.handshakeId(), new E2EAuthPayload(auth.authentication(), invalid));
            throw new AssertionError("Invalid AUTH displaced the other handshake");
        } catch (GeneralSecurityException expected) {
        }
        var result = b.processAuth(winner.handshakeId(), auth);
        assertTrue(result.superseded().equals(List.of(loser.handshakeId())), "Losing initiator was not superseded");
        receive(a, high, low, "early", encrypt(b, high, low, "early"));
        a.processReady(winner.handshakeId(), result.ready());
        exchange(a, b, low, high);
        try {
            b.processReady(loser.handshakeId(), result.ready());
            throw new AssertionError("Superseded READY installed a key");
        } catch (EndToEndHandshakeService.SupersededHandshakeException expected) {
        }
        exchange(a, b, low, high);
    }

    private static void checkRefresh(EndToEndHandshakeService a, EndToEndHandshakeService b, NodeIdentity low,
            NodeIdentity high) throws Exception {
        byte[] old = encrypt(b, high, low, "old");
        var state = a.beginHandshake(high.nodeId());
        var reply = b.processHello(state.handshakeId(), low.nodeId(), state.localSession().payload());
        var auth = a.processHelloReply(state.handshakeId(), reply);
        var ready = b.processAuth(state.handshakeId(), auth).ready();
        receive(b, low, high, "pre-ready-old", encrypt(a, low, high, "pre-ready-old"));
        receive(a, high, low, "pre-ready-new", encrypt(b, high, low, "pre-ready-new"));
        a.processReady(state.handshakeId(), ready);
        receive(a, high, low, "old", old);
        exchange(a, b, low, high);
        a.removeExpiredHandshakes(System.nanoTime() + TimeUnit.SECONDS.toNanos(31));
        try {
            receive(a, high, low, "old", old);
            throw new AssertionError("Expired key decrypted data");
        } catch (AEADBadTagException expected) {
        }
        exchange(a, b, low, high);
        byte[] altered = encrypt(b, high, low, "altered");
        altered[altered.length - 1] ^= 1;
        try {
            receive(a, high, low, "altered", altered);
            throw new AssertionError("Invalid tag accepted");
        } catch (AEADBadTagException expected) {
        }
    }

    private static final class QueuedRouting extends DataRoutingService {

        private final ArrayDeque<Packet> queue;

        QueuedRouting(String id, ArrayDeque<Packet> queue) {
            super(id, new PeerManager(new ConnectionManager(), id), new RoutingTable(id, new NetworkStatistics()),
                    _ -> {
                    }, new NetworkStatistics());
            this.queue = queue;
        }

        @Override
        public void sendRoutedPacket(Packet packet) {
            sendAlongPath(packet, List.of(packet.sourceId(), packet.destinationId()));
        }

        @Override
        public void sendAlongPath(Packet packet, List<String> path) {
            queue.addLast(new Packet(packet.type(), packet.sourceId(), packet.destinationId(), packet.requestId(),
                    path.size() - 1, path, path.size() - 1, packet.payload()));
        }
    }

    private static void deliver(Packet packet, NodeIdentity low, E2ESessionCoordinator a, E2ESessionCoordinator b) {
        (low.nodeId().equals(packet.destinationId()) ? a : b).handleDelivered(packet);
    }

    private static void checkCoordinator(EndToEndHandshakeService sa, EndToEndHandshakeService sb, NodeIdentity low,
            NodeIdentity high) throws Exception {
        var queue = new ArrayDeque<Packet>();
        var mapper = JsonDecoding.createMapper();
        var a = new E2ESessionCoordinator(low, sa, new QueuedRouting(low.nodeId(), queue), mapper);
        var b = new E2ESessionCoordinator(high, sb, new QueuedRouting(high.nodeId(), queue), mapper);
        var first = a.establishSession(high.nodeId());
        var second = b.establishSession(low.nodeId());
        while (!queue.isEmpty())
            deliver(queue.removeFirst(), low, a, b);
        first.get(1, TimeUnit.SECONDS);
        second.get(1, TimeUnit.SECONDS);
        exchange(sa, sb, low, high);

        var delayed = b.establishSession(low.nodeId());
        for (int i = 0; i < 3; i++)
            deliver(queue.removeFirst(), low, a, b);
        var lateReady = queue.removeFirst();
        assertTrue(lateReady.type() == PacketType.E2E_READY && !delayed.isDone(), "READY was not delayed");
        byte[] inFlight = encrypt(sa, low, high, "losing-session-data");
        var winner = a.establishSession(high.nodeId());
        while (!queue.isEmpty())
            deliver(queue.removeFirst(), low, a, b);
        winner.get(1, TimeUnit.SECONDS);
        delayed.get(1, TimeUnit.SECONDS);
        deliver(lateReady, low, a, b);
        receive(sb, low, high, "losing-session-data", inFlight);
        exchange(sa, sb, low, high);

        var reverse = b.establishSession(low.nodeId());
        while (!queue.isEmpty())
            deliver(queue.removeFirst(), low, a, b);
        reverse.get(1, TimeUnit.SECONDS);
        exchange(sa, sb, low, high);
    }

    @Test
    void retainsBoundedReceiveTransitionsDuringCollision(@TempDir Path root) throws Exception {
        try {
            var first = identity();
            var second = identity();
            var low = first.nodeId().compareTo(second.nodeId()) < 0 ? first : second;
            var high = low == first ? second : first;
            try (var a = service(low, root.resolve("a.db")); var b = service(high, root.resolve("b.db"))) {
                checkCrossed(a, b, low, high, false);
                checkCrossed(a, b, low, high, true);
                checkRefresh(a, b, low, high);
                checkCoordinator(a, b, low, high);
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.delete(path);
            }
        }
    }
}
