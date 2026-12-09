package io.github.q7nm.sencentra.files.transfer;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.transit.FileRouteRefusal;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.network.transport.netty.NettyTestLinks;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.codec.FrameCodec;
import io.github.q7nm.sencentra.protocol.payload.files.FileChunkPayload;
import io.github.q7nm.sencentra.protocol.payload.files.FileProofPayload;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.routing.RelayPolicy;
import io.github.q7nm.sencentra.routing.RoutingTable;
import io.github.q7nm.sencentra.security.session.AuthService;
import io.github.q7nm.sencentra.security.session.E2ESessionCoordinator;
import io.github.q7nm.sencentra.security.session.EndToEndHandshakeService;
import io.github.q7nm.sencentra.security.session.HelloService;
import io.github.q7nm.sencentra.security.session.KeyAgreementService;
import io.github.q7nm.sencentra.security.session.KeyConfirmationService;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Tag("integration")
@Tag("file-refusal")
@Timeout(180)
final class FileRefusalIT {

    private static final ObjectMapper MAPPER = JsonDecoding.createMapper();
    private static final String A = "a".repeat(64), B = "b".repeat(64), S = "c".repeat(64);

    @Test
    void authenticatesRefusalsAndPreservesRetryState(@TempDir Path directory) throws Exception {
        NodeIdentity relay = identity();
        List<String> path = List.of(A, S, relay.nodeId(), B);
        Packet original = chunk(path);
        var attempt = FileRouteRefusal.Attempt.from(original, path);
        Packet refusal = FileRouteRefusal.create(relay, attempt, FileRouteRefusal.Reason.POLICY, MAPPER);
        assertTrue(refusal.path().equals(List.of(relay.nodeId(), S, A)), "reverse prefix");
        var payload = FileRouteRefusal.read(refusal, MAPPER);
        assertTrue(FileRouteRefusal.verifies(refusal, payload, attempt), "valid signature");
        AtomicLong clock = new AtomicLong();
        var tracker = new FileAttemptTracker(clock::get);
        tracker.register(attempt, 0, 1000);
        assertTrue(rejected(tracker, mutated(refusal, "reason", "RATE")), "modified reason");
        assertTrue(rejected(tracker, mutated(refusal, "transferId", UUID.randomUUID().toString())), "other transfer");
        assertTrue(rejected(tracker, mutated(refusal, "fileBytes", "1")), "coerced size");
        var foreign = identity();
        var spoof = FileRouteRefusal.create(foreign, FileRouteRefusal.Attempt
                .from(chunk(List.of(A, S, foreign.nodeId(), B)), List.of(A, S, foreign.nodeId(), B)),
                FileRouteRefusal.Reason.POLICY, MAPPER);
        assertTrue(rejected(tracker, spoof), "foreign attempt");
        var wrongPath = new Packet(refusal.type(), refusal.sourceId(), refusal.destinationId(), refusal.requestId(), 1,
                List.of(relay.nodeId(), A), 1, refusal.payload());
        assertTrue(rejected(tracker, wrongPath), "different return path");
        byte[] bad = payload.signature();
        bad[0] ^= 1;
        var badNode = ((ObjectNode) refusal.payload()).deepCopy().put("signature", bad);
        assertTrue(rejected(tracker, withPayload(refusal, badNode)), "invalid signature");
        assertTrue(tracker.accept(refusal, MAPPER) != null, "current refusal consumed");
        assertTrue(rejected(tracker, refusal), "replay");
        tracker.register(attempt, 0, 1000);
        clock.addAndGet(TimeUnit.SECONDS.toNanos(31));
        assertTrue(rejected(tracker, refusal), "expired attempt");
        tracker.register(attempt, 0, 1000);
        tracker.acknowledged(attempt.transferId(), 0);
        assertTrue(rejected(tracker, refusal), "already acknowledged");
        tracker.register(attempt, 0, 1000);
        var newer = new FileRouteRefusal.Attempt(UUID.randomUUID().toString(), attempt.type(), attempt.transferId(),
                attempt.fileBytes(), attempt.index(), attempt.path());
        tracker.register(newer, 0, 2000);
        assertTrue(rejected(tracker, refusal), "superseded attempt");

        checkWindowAttempts(relay, path);
        checkRelay(relay, directory);
    }

    private static void checkWindowAttempts(NodeIdentity relay, List<String> path) throws Exception {
        var clock = new AtomicLong();
        var tracker = new FileAttemptTracker(clock::get);
        String id = UUID.randomUUID().toString();
        long bytes = FileManifest.CHUNK_BYTES + 1L;
        var first = new FileRouteRefusal.Attempt(UUID.randomUUID().toString(), PacketType.FILE_CHUNK, id, bytes, 0,
                path);
        var second = new FileRouteRefusal.Attempt(UUID.randomUUID().toString(), PacketType.FILE_CHUNK, id, bytes, 1,
                path);
        var firstRefusal = FileRouteRefusal.create(relay, first, FileRouteRefusal.Reason.RATE, MAPPER);
        var secondRefusal = FileRouteRefusal.create(relay, second, FileRouteRefusal.Reason.POLICY, MAPPER);
        var firstPending = tracker.register(first, 0, 1000);
        tracker.register(second, 1, 2000);
        var accepted = tracker.accept(secondRefusal, MAPPER);
        assertTrue(accepted != null && accepted.pending().attempt().equals(second), "later chunk refusal matched");
        assertTrue(rejected(tracker, secondRefusal), "later chunk refusal consumed once");
        assertTrue(tracker.takeDue(id, 0, 1000).equals(firstPending), "earlier chunk still pending");

        tracker.register(first, 0, 3000);
        tracker.register(second, 1, 3000);
        tracker.acknowledged(id, 1);
        assertTrue(rejected(tracker, secondRefusal), "acknowledged later chunk refusal rejected");
        assertTrue(tracker.accept(firstRefusal, MAPPER) != null, "earlier chunk refusal still valid");

        tracker.register(first, 0, 4000);
        var replacement = new FileRouteRefusal.Attempt(UUID.randomUUID().toString(), PacketType.FILE_CHUNK, id, bytes,
                1, path);
        tracker.register(second, 1, 4000);
        var replacementPending = tracker.register(replacement, 1, 5000);
        assertTrue(rejected(tracker, secondRefusal), "superseded later chunk refusal rejected");
        assertTrue(tracker.accept(firstRefusal, MAPPER) != null, "replacement leaves earlier chunk intact");
        assertTrue(tracker.takeDue(id, 1, 4999) == null, "replacement deadline retained");
        assertTrue(tracker.takeDue(id, 1, 5000).equals(replacementPending), "replacement due once");

        var finish = new FileRouteRefusal.Attempt(UUID.randomUUID().toString(), PacketType.FILE_FINISH, id, bytes, -1,
                path);
        var finishPending = tracker.register(finish, 2, 6000);
        assertTrue(tracker.takeDue(id, 1, 6000) == null, "finish not confused with chunk");
        assertTrue(tracker.takeDue(id, 2, 6000).equals(finishPending), "finish uses completion prefix");
        tracker.register(finish, 2, 7000);
        tracker.acknowledged(id, 2);
        assertTrue(rejected(tracker, FileRouteRefusal.create(relay, finish, FileRouteRefusal.Reason.RATE, MAPPER)),
                "completed finish refusal rejected");
    }

    private static void checkRelay(NodeIdentity relay, Path directory) throws Exception {
        NodeIdentity sender = identity();
        var statistics = new NetworkStatistics();
        var codec = new FrameCodec(statistics);
        var errors = new LinkedBlockingQueue<Throwable>();
        var atA = new LinkedBlockingQueue<Packet>();
        var atB = new LinkedBlockingQueue<Packet>();
        try (var links = new NettyTestLinks(codec, errors::add); var manager = new ConnectionManager()) {
            var a = links.connect();
            var b = links.connect();
            a.client().setPacketHandler(atA::add);
            b.client().setPacketHandler(atB::add);
            var peers = new PeerManager(manager, relay.nodeId());
            peers.registerAuthenticatedPeer(sender.nodeId(), a.server());
            peers.registerAuthenticatedPeer(B, b.server());
            var routing = new DataRoutingService(relay.nodeId(), peers, new RoutingTable(relay.nodeId(), statistics),
                    p -> {
                    }, statistics);
            routing.setFileRefusalIdentity(relay);
            List<String> path = List.of(sender.nodeId(), relay.nodeId(), B);
            Packet original = chunk(path);
            routing.processRoutedPacket(original, sender.nodeId());
            Packet rejection = atA.poll(2, TimeUnit.SECONDS);
            assertTrue(rejection != null && rejection.type() == PacketType.FILE_REJECT, "relay emits refusal");
            assertTrue(FileRouteRefusal.verifies(rejection, FileRouteRefusal.read(rejection, MAPPER),
                    FileRouteRefusal.Attempt.from(original, path)), "actual relay signature");
            assertTrue(statistics.snapshot().failedForwardings() == 1 && statistics.snapshot().relayedPackets() == 0,
                    "denied forwarding counted");
            assertTrue(atB.poll(250, TimeUnit.MILLISECONDS) == null, "Denied packet reached recipient");
            assertTrue(errors.isEmpty(), "Unexpected transport error: " + errors.peek());
            checkLocalDelivery(sender, relay, original, rejection, manager, directory);
            routing.setFileRelayPolicy(new RelayPolicy(100 * 1024 * 1024L));
            b.server().close();
            checkUnreachable(relay, sender, routing, atA, chunk(path));
            Packet finish = new Packet(PacketType.FILE_FINISH, sender.nodeId(), B, UUID.randomUUID().toString(), 2,
                    path, 1,
                    MAPPER.valueToTree(new FileProofPayload(UUID.randomUUID().toString(), 1, -1, new byte[32])));
            checkUnreachable(relay, sender, routing, atA, finish);
            forwardFailure(routing, sender, mutated(original, "ciphertext", "AAAA"));
            assertTrue(atA.poll(250, TimeUnit.MILLISECONDS) == null, "invalid chunk generated a refusal");
            Packet ack = new Packet(PacketType.FILE_ACK, sender.nodeId(), B, UUID.randomUUID().toString(), 2, path, 1,
                    finish.payload());
            forwardFailure(routing, sender, ack);
            assertTrue(atA.poll(250, TimeUnit.MILLISECONDS) == null, "ACK generated a refusal");
        }
    }

    private static void checkUnreachable(NodeIdentity relay, NodeIdentity sender, DataRoutingService routing,
            LinkedBlockingQueue<Packet> received, Packet original) throws Exception {
        forwardFailure(routing, sender, original);
        Packet notice = received.poll(2, TimeUnit.SECONDS);
        if (notice == null)
            throw new AssertionError("Missing unreachable refusal");
        assertTrue(notice.type() == PacketType.FILE_REJECT, "unexpected refusal type");
        var attempt = FileRouteRefusal.Attempt.from(original, original.path());
        var payload = FileRouteRefusal.read(notice, MAPPER);
        assertTrue(
                payload.reason() == FileRouteRefusal.Reason.UNREACHABLE && notice.sourceId().equals(relay.nodeId())
                        && FileRouteRefusal.verifies(notice, payload, attempt),
                "unreachable refusal must authenticate the failed attempt");
        var tracker = new FileAttemptTracker();
        tracker.register(attempt, Math.max(0, attempt.index()), 1000);
        assertTrue(rejected(tracker, mutated(notice, "reason", "POLICY")), "changed unreachable reason");
        var accepted = tracker.accept(notice, MAPPER);
        assertTrue(accepted != null && accepted.reason() == FileRouteRefusal.Reason.UNREACHABLE,
                "valid unreachable refusal rejected");
        assertTrue(rejected(tracker, notice), "replayed unreachable refusal");
    }

    private static void forwardFailure(DataRoutingService routing, NodeIdentity sender, Packet packet) {
        try {
            routing.processRoutedPacket(packet, sender.nodeId());
            throw new AssertionError("Expected disconnected next hop");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Peer is not connected"), "unexpected failure");
        }
    }

    private static void checkLocalDelivery(NodeIdentity sender, NodeIdentity relay, Packet original, Packet rejection,
            ConnectionManager manager, Path directory) throws Exception {
        var statistics = new NetworkStatistics();
        var delivered = new LinkedBlockingQueue<Packet>();
        var handled = new LinkedBlockingQueue<Packet>();
        var peers = new PeerManager(manager, sender.nodeId());
        var routing = new DataRoutingService(sender.nodeId(), peers, new RoutingTable(sender.nodeId(), statistics),
                delivered::add, statistics);
        var database = new DatabaseManager(directory.resolve("unused.db"));
        var handshake = new EndToEndHandshakeService(sender, new HelloService(), new AuthService(),
                new KeyAgreementService(), new KeyConfirmationService(), new PeerStorage(database));
        var coordinator = new E2ESessionCoordinator(sender, handshake, routing, MAPPER);
        coordinator.setDataHandler(handled::add);

        routing.processRoutedPacket(rejection, relay.nodeId());
        coordinator.handleDelivered(delivered.remove());
        Packet received = handled.remove();
        assertTrue(received == rejection && LiveFileTransferService.handles(received.type()),
                "local refusal reaches file handler");
        var tracker = new FileAttemptTracker();
        tracker.register(FileRouteRefusal.Attempt.from(original, original.path()), 0, 1000);
        assertTrue(tracker.accept(received, MAPPER) != null, "routed refusal consumes active attempt");
        assertTrue(rejected(tracker, received), "routed refusal replay rejected");
    }

    private static Packet chunk(List<String> path) {
        return new Packet(PacketType.FILE_CHUNK, path.getFirst(), path.getLast(), UUID.randomUUID().toString(),
                path.size() - 1, path, 1,
                MAPPER.valueToTree(new FileChunkPayload(UUID.randomUUID().toString(), 1, 0, new byte[30])));
    }

    private static NodeIdentity identity() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return new NodeIdentity(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pair.getPublic().getEncoded())),
                pair);
    }

    private static Packet mutated(Packet p, String field, String value) {
        return withPayload(p, ((ObjectNode) p.payload()).deepCopy().put(field, value));
    }

    private static Packet withPayload(Packet p, ObjectNode payload) {
        return new Packet(p.type(), p.sourceId(), p.destinationId(), p.requestId(), p.ttl(), p.path(), p.hopIndex(),
                payload);
    }

    private static boolean rejected(FileAttemptTracker tracker, Packet packet) throws Exception {
        try {
            return tracker.accept(packet, MAPPER) == null;
        } catch (IllegalArgumentException | SecurityException | GeneralSecurityException expected) {
            return true;
        }
    }
}
