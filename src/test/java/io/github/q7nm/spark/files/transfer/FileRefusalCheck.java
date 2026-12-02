package io.github.q7nm.spark.files.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.q7nm.spark.files.transit.FileRouteRefusal;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.network.metrics.NetworkStatistics;
import io.github.q7nm.spark.network.transport.ConnectionManager;
import io.github.q7nm.spark.network.transport.SocketPeerConnection;
import io.github.q7nm.spark.peer.PeerManager;
import io.github.q7nm.spark.protocol.FrameCodec;
import io.github.q7nm.spark.protocol.Packet;
import io.github.q7nm.spark.protocol.PacketType;
import io.github.q7nm.spark.protocol.payload.files.FileChunkPayload;
import io.github.q7nm.spark.routing.DataRoutingService;
import io.github.q7nm.spark.routing.RoutingTable;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public final class FileRefusalCheck {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String A = "a".repeat(64), B = "b".repeat(64), S = "c".repeat(64);

    public static void main(String[] args) throws Exception {
        NodeIdentity relay = identity();
        List<String> path = List.of(A, S, relay.nodeId(), B);
        Packet original = chunk(path);
        var attempt = FileRouteRefusal.Attempt.from(original, path);
        Packet refusal = FileRouteRefusal.create(relay, attempt, FileRouteRefusal.Reason.POLICY, MAPPER);
        require(refusal.path().equals(List.of(relay.nodeId(), S, A)), "reverse prefix");
        var payload = FileRouteRefusal.read(refusal, MAPPER);
        require(FileRouteRefusal.verifies(refusal, payload, attempt), "valid signature");
        AtomicLong clock = new AtomicLong();
        var tracker = new FileAttemptTracker(clock::get);
        tracker.register(attempt, 0, 1000);
        require(rejected(tracker, mutated(refusal, "reason", "RATE")), "modified reason");
        require(rejected(tracker, mutated(refusal, "transferId", UUID.randomUUID().toString())), "other transfer");
        require(rejected(tracker, mutated(refusal, "fileBytes", "1")), "coerced size");
        var foreign = identity();
        var spoof = FileRouteRefusal.create(foreign, FileRouteRefusal.Attempt.from(
                chunk(List.of(A, S, foreign.nodeId(), B)), List.of(A, S, foreign.nodeId(), B)),
                FileRouteRefusal.Reason.POLICY, MAPPER);
        require(rejected(tracker, spoof), "foreign attempt");
        var wrongPath = new Packet(refusal.type(), refusal.sourceId(), refusal.destinationId(), refusal.requestId(),
                1, List.of(relay.nodeId(), A), 1, refusal.payload());
        require(rejected(tracker, wrongPath), "different return path");
        byte[] bad = payload.signature();
        bad[0] ^= 1;
        var badNode = ((ObjectNode) refusal.payload()).deepCopy().put("signature", bad);
        require(rejected(tracker, withPayload(refusal, badNode)), "invalid signature");
        require(tracker.accept(refusal, MAPPER) != null, "current refusal consumed");
        require(rejected(tracker, refusal), "replay");
        tracker.register(attempt, 0, 1000);
        clock.addAndGet(TimeUnit.SECONDS.toNanos(31));
        require(rejected(tracker, refusal), "expired attempt");
        tracker.register(attempt, 0, 1000);
        tracker.acknowledged(attempt.transferId(), 0);
        require(rejected(tracker, refusal), "already acknowledged");
        tracker.register(attempt, 0, 1000);
        var newer = new FileRouteRefusal.Attempt(UUID.randomUUID().toString(), attempt.type(),
                attempt.transferId(), attempt.fileBytes(), attempt.index(), attempt.path());
        tracker.register(newer, 0, 2000);
        require(rejected(tracker, refusal), "superseded attempt");

        checkRelay(relay);
        System.out.println("SPARK authenticated file relay refusal checks passed");
    }

    private static void checkRelay(NodeIdentity relay) throws Exception {
        var statistics = new NetworkStatistics();
        var codec = new FrameCodec(statistics);
        var loop = InetAddress.getLoopbackAddress();
        try (var listener = new ServerSocket(0, 4, loop);
                var a = new Socket(loop, listener.getLocalPort());
                var relayA = listener.accept();
                var b = new Socket(loop, listener.getLocalPort());
                var relayB = listener.accept();
                var manager = new ConnectionManager()) {
            a.setSoTimeout(2000);
            b.setSoTimeout(250);
            var peers = new PeerManager(manager, relay.nodeId());
            peers.registerAuthenticatedPeer(A, new SocketPeerConnection(relayA, codec, p -> {}, e -> {}));
            peers.registerAuthenticatedPeer(B, new SocketPeerConnection(relayB, codec, p -> {}, e -> {}));
            var routing = new DataRoutingService(relay.nodeId(), peers,
                    new RoutingTable(relay.nodeId(), statistics), p -> {}, statistics);
            routing.setFileRefusalIdentity(relay);
            List<String> path = List.of(A, relay.nodeId(), B);
            Packet original = chunk(path);
            routing.processRoutedPacket(original, A);
            Packet rejection = codec.read(a.getInputStream());
            require(rejection.type() == PacketType.FILE_REJECT, "relay emits refusal");
            require(FileRouteRefusal.verifies(rejection, FileRouteRefusal.read(rejection, MAPPER),
                    FileRouteRefusal.Attempt.from(original, path)), "actual relay signature");
            require(statistics.snapshot().failedForwardings() == 1
                    && statistics.snapshot().relayedPackets() == 0, "denied forwarding counted");
            try {
                b.getInputStream().read();
                throw new AssertionError("Denied packet reached recipient");
            } catch (SocketTimeoutException expected) {
            }
        }
    }

    private static Packet chunk(List<String> path) {
        return new Packet(PacketType.FILE_CHUNK, path.getFirst(), path.getLast(), UUID.randomUUID().toString(),
                path.size() - 1, path, 1, MAPPER.valueToTree(
                    new FileChunkPayload(UUID.randomUUID().toString(), 1, 0, new byte[30])));
    }

    private static NodeIdentity identity() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return new NodeIdentity(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(pair.getPublic().getEncoded())), pair);
    }

    private static Packet mutated(Packet p, String field, String value) {
        return withPayload(p, ((ObjectNode) p.payload()).deepCopy().put(field, value));
    }

    private static Packet withPayload(Packet p, ObjectNode payload) {
        return new Packet(p.type(), p.sourceId(), p.destinationId(), p.requestId(), p.ttl(),
                p.path(), p.hopIndex(), payload);
    }

    private static boolean rejected(FileAttemptTracker tracker, Packet packet) throws Exception {
        try {
            return tracker.accept(packet, MAPPER) == null;
        } catch (IllegalArgumentException | SecurityException | java.security.GeneralSecurityException expected) {
            return true;
        }
    }

    private static void require(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }
}
