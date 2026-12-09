package io.github.q7nm.sencentra.messaging;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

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
import io.github.q7nm.sencentra.protocol.codec.FrameCodec;
import io.github.q7nm.sencentra.protocol.payload.messaging.DataPayload;
import io.github.q7nm.sencentra.protocol.payload.messaging.SessionMissingPayload;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.routing.Route;
import io.github.q7nm.sencentra.routing.RoutingTable;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.session.SessionKeys;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

import tools.jackson.databind.ObjectMapper;

@Tag("integration")
@Tag("session-recovery")
@Timeout(180)
final class SessionRecoveryIT {

    private static final ObjectMapper MAPPER = JsonDecoding.createMapper();
    private static final MessageSignatureService SIGNATURES = new MessageSignatureService();

    private static void reject(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Invalid packet was accepted");
        } catch (IllegalStateException expected) {
        }
    }

    private static NodeIdentity identity() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return new NodeIdentity(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pair.getPublic().getEncoded())),
                pair);
    }

    private static final class CaptureRouting extends DataRoutingService {

        private final List<Packet> sent = new ArrayList<>();
        private final String relay;

        CaptureRouting(String id, String relay, NetworkStatistics statistics) {
            super(id, new PeerManager(new ConnectionManager(), id), new RoutingTable(id, statistics), packet -> {
            }, statistics);
            this.relay = relay;
        }

        @Override
        public void sendRoutedPacket(Packet packet) {
            sendAlongPath(packet, List.of(packet.sourceId(), relay, packet.destinationId()));
        }

        @Override
        public void sendRoutedPacket(Packet packet, @Nullable Route preferred) {
            if (preferred == null)
                sendRoutedPacket(packet);
            else
                sendAlongPath(packet, preferred.path());
        }

        @Override
        public void sendAlongPath(Packet packet, List<String> path) {
            sent.add(new Packet(packet.type(), packet.sourceId(), packet.destinationId(), packet.requestId(), 1, path,
                    path.size() - 1, packet.payload()));
        }

        Packet take(PacketType type) {
            assertTrue(sent.size() == 1, "Expected one outbound packet, found " + sent.size());
            Packet packet = sent.removeFirst();
            assertTrue(packet.type() == type, "Unexpected outbound " + packet.type());
            return packet;
        }
    }

    private static Packet notice(Packet original, SessionMissingPayload payload) {
        return new Packet(PacketType.SESSION_MISSING, original.sourceId(), original.destinationId(),
                original.requestId(), original.ttl(), original.path(), original.hopIndex(),
                MAPPER.valueToTree(payload));
    }

    private static Packet data(Packet original, DataPayload payload) {
        return new Packet(PacketType.DATA, original.sourceId(), original.destinationId(), original.requestId(),
                original.ttl(), original.path(), original.hopIndex(), MAPPER.valueToTree(payload));
    }

    private static long retryAt(DatabaseManager database, String id) throws Exception {
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("SELECT next_attempt_at FROM messages WHERE message_id=?")) {
            query.setString(1, id);
            try (var result = query.executeQuery()) {
                assertTrue(result.next(), "Missing outbox row");
                return result.getLong(1);
            }
        }
    }

    private static void checkTransport(Path root) throws Exception {
        NodeIdentity a = identity(), b = identity(), relay = identity();
        var adb = new DatabaseManager(root.resolve("a.db"));
        var bdb = new DatabaseManager(root.resolve("b.db"));
        adb.initializeRuntime();
        bdb.initializeRuntime();
        var as = new MessageStorage(adb);
        var bs = new MessageStorage(bdb);
        var ap = new PeerStorage(adb);
        var bp = new PeerStorage(bdb);
        ap.rememberAuthenticatedPeer(b.nodeId(), b.keyPair().getPublic().getEncoded());
        bp.rememberAuthenticatedPeer(a.nodeId(), a.keyPair().getPublic().getEncoded());
        var ar = new CaptureRouting(a.nodeId(), relay.nodeId(), new NetworkStatistics());
        var br = new CaptureRouting(b.nodeId(), relay.nodeId(), new NetworkStatistics());
        var route = new Route(b.nodeId(), relay.nodeId(), List.of(a.nodeId(), relay.nodeId(), b.nodeId()), 2, 0,
                Long.MAX_VALUE);
        byte[] oldKey = new byte[32], newKey = new byte[32];
        Arrays.fill(oldKey, (byte) 1);
        Arrays.fill(newKey, (byte) 2);
        var refreshed = new AtomicBoolean();
        var recipientSession = new AtomicBoolean();
        try (var ah = new HistoryEncryptionService(new byte[32]); var bh = new HistoryEncryptionService(new byte[32])) {
            var am = new MessagingService(a,
                    peer -> Optional
                            .of(new SessionKeys(refreshed.get() ? newKey : oldKey, refreshed.get() ? newKey : oldKey)),
                    ar, ap, as, new EncryptionService(), ah, SIGNATURES, MAPPER);
            var bm = new MessagingService(b,
                    peer -> recipientSession.get() ? Optional.of(new SessionKeys(newKey, newKey)) : Optional.empty(),
                    br, bp, bs, new EncryptionService(), bh, SIGNATURES, MAPPER);
            String id = am.enqueueMessage(b.nodeId(), "session recovery", null, false);
            am.sendQueuedMessage(as.findMessageById(id).orElseThrow(), route);
            Packet original = ar.take(PacketType.DATA);
            var originalData = JsonDecoding.tree(MAPPER, original.payload(), DataPayload.class);
            long deadline = retryAt(adb, id);
            assertTrue(deadline > System.currentTimeMillis() + 20_000, "Missing fallback deadline");
            byte[] badSignature = originalData.signature();
            badSignature[0] ^= 1;
            reject(() -> bm.handleDelivered(
                    data(original, new DataPayload(id, originalData.encryptedPayload(), badSignature))));
            assertTrue(br.sent.isEmpty(), "Invalid signature triggered recovery");
            byte[] badEnvelope = originalData.encryptedPayload();
            badEnvelope[0] = 2;
            byte[] signedBad = SIGNATURES.sign(a.keyPair().getPrivate(), id, a.nodeId(), b.nodeId(), badEnvelope);
            reject(() -> bm.handleDelivered(data(original, new DataPayload(id, badEnvelope, signedBad))));
            assertTrue(br.sent.isEmpty(), "Invalid envelope triggered recovery");
            recipientSession.set(true);
            reject(() -> bm.handleDelivered(original));
            assertTrue(br.sent.isEmpty(), "Wrong key with an existing session triggered recovery");
            recipientSession.set(false);
            bm.handleDelivered(original);
            Packet missing = br.take(PacketType.SESSION_MISSING);
            assertTrue(missing.path().equals(original.path().reversed()), "Wrong reverse route");
            assertTrue(bs.findMessageById(id).isEmpty(), "Missing-session DATA was stored");
            var payload = JsonDecoding.tree(MAPPER, missing.payload(), SessionMissingPayload.class);
            assertTrue(MessageDigest.isEqual(payload.ciphertextHash(),
                    SessionRecovery.hash(originalData.encryptedPayload())), "Recovery hash not bound to DATA");
            assertTrue(SIGNATURES.verifySessionMissing(b.keyPair().getPublic(), id, b.nodeId(), a.nodeId(),
                    payload.ciphertextHash(), payload.signature()), "Recovery signature invalid");
            assertTrue(!SIGNATURES.verify(b.keyPair().getPublic(), id, b.nodeId(), a.nodeId(), payload.ciphertextHash(),
                    payload.signature()), "Cross-domain signature accepted");
            var codec = new FrameCodec(new NetworkStatistics());
            Packet wire = codec.decodePayload(codec.encodePayload(missing));
            bm.handleDelivered(original);
            assertTrue(br.sent.isEmpty(), "Per-peer notice cooldown bypassed");
            byte[] altered = payload.signature();
            altered[0] ^= 1;
            reject(() -> am.handleDelivered(
                    notice(missing, new SessionMissingPayload(id, payload.ciphertextHash(), altered))));
            assertTrue(retryAt(adb, id) == deadline, "Forged notice changed retry deadline");
            byte[] wrongHash = payload.ciphertextHash();
            wrongHash[0] ^= 1;
            byte[] wrongHashSignature = SIGNATURES.signSessionMissing(b.keyPair().getPrivate(), id, b.nodeId(),
                    a.nodeId(), wrongHash);
            am.handleDelivered(notice(missing, new SessionMissingPayload(id, wrongHash, wrongHashSignature)));
            assertTrue(retryAt(adb, id) == deadline, "Wrong attempt hash accepted");
            assertTrue(!as.expediteTransmission(id, a.nodeId(), b.nodeId(), originalData.encryptedPayload(),
                    deadline + 1, System.currentTimeMillis()), "Wrong retry deadline accepted");
            am.handleDelivered(wire);
            long now = System.currentTimeMillis();
            assertTrue(retryAt(adb, id) <= now, "Valid notice did not expedite");
            var pending = as.findNextPending(a.nodeId(), now, Set.of()).orElseThrow();
            assertTrue(pending.messageId().equals(id), "Wrong pending message");
            assertTrue(as.reserveAttempt(id, now, now + 60_000), "Cannot reserve retry");
            am.handleDelivered(wire);
            assertTrue(retryAt(adb, id) == now + 60_000, "Replay changed active retry reservation");
            refreshed.set(true);
            recipientSession.set(true);
            am.sendQueuedMessage(pending, route);
            Packet retried = ar.take(PacketType.DATA);
            var retryData = JsonDecoding.tree(MAPPER, retried.payload(), DataPayload.class);
            assertTrue(!Arrays.equals(originalData.encryptedPayload(), retryData.encryptedPayload()),
                    "Old ciphertext reused");
            long freshDeadline = retryAt(adb, id);
            am.handleDelivered(wire);
            assertTrue(retryAt(adb, id) == freshDeadline, "Stale notice changed new transmission");
            bm.handleDelivered(retried);
            Packet ack = br.take(PacketType.DELIVERY_ACK);
            am.handleDelivered(ack);
            assertTrue("DELIVERED".equals(as.findMessageById(id).orElseThrow().status()), "Delivery not acknowledged");
            assertTrue("RECEIVED".equals(bs.findMessageById(id).orElseThrow().status()), "Message not stored");
            recipientSession.set(false);
            bm.handleDelivered(retried);
            br.take(PacketType.DELIVERY_ACK);
            am.handleDelivered(wire);
            assertTrue(retryAt(adb, id) == 0, "Delivered message revived");
            assertTrue(!as.expediteTransmission(id, a.nodeId(), b.nodeId(), retryData.encryptedPayload(), freshDeadline,
                    System.currentTimeMillis()), "Terminal state expedited");
            String next = am.enqueueMessage(b.nodeId(), "fallback", null, false);
            am.sendQueuedMessage(as.findMessageById(next).orElseThrow(), route);
            Packet dropped = ar.take(PacketType.DATA);
            bm.handleDelivered(dropped);
            assertTrue(retryAt(adb, next) > System.currentTimeMillis() + 20_000, "Fallback timer lost");
        }
    }

    private static void checkRegistry() throws Exception {
        var recovery = new SessionRecovery();
        byte[] hash = SessionRecovery.hash(new byte[] { 1 });
        String id = UUID.randomUUID().toString();
        recovery.remember(id, "peer", hash, 1000);
        var attempt = recovery.find(id, "peer", hash, 1).orElseThrow();
        assertTrue(recovery.find(id, "other", hash, 1).isEmpty(), "Foreign attempt accepted");
        assertTrue(recovery.find(id, "peer", hash, 1000).isEmpty(), "Expired attempt accepted");
        assertTrue(recovery.claim(id, attempt, 2), "Valid attempt not claimed");
        assertTrue(!recovery.claim(id, attempt, 2), "Replay claimed twice");
        recovery.remember(id, "peer", hash, 1000);
        assertTrue(!recovery.claim(id, attempt, 2), "Stale registration claimed");
        assertTrue(!recovery.claim(id, recovery.find(id, "peer", hash, 1).orElseThrow(), 2), "Cooldown bypassed");
    }

    @Test
    void recoversOnLostSession(@TempDir Path root) throws Exception {
        try {
            checkTransport(root);
            checkRegistry();
        } finally {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(file);
            }
        }
    }
}
