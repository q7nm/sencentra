package io.github.q7nm.sencentra.network.transport;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.config.preferences.NetworkPreferences;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.transit.FileRouteRefusal;
import io.github.q7nm.sencentra.network.discovery.NetworkAddresses;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.netty.NettyTransport;
import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.RouteRequirements;
import io.github.q7nm.sencentra.protocol.payload.files.FileChunkPayload;
import io.github.q7nm.sencentra.protocol.payload.files.FileProofPayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.AuthPayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.HelloPayload;
import io.github.q7nm.sencentra.protocol.payload.messaging.DataPayload;
import io.github.q7nm.sencentra.protocol.payload.messaging.TypingPayload;
import io.github.q7nm.sencentra.protocol.payload.peer.PeerAnnouncePayload;
import io.github.q7nm.sencentra.protocol.payload.routing.RouteReplyPayload;
import io.github.q7nm.sencentra.protocol.payload.routing.RouteRequestPayload;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

import tools.jackson.databind.node.ObjectNode;

@Tag("integration")
@Tag("core-hardening")
@Timeout(180)
final class TransportHardeningIT {

    private static byte[] frame(byte[] body) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeInt(body.length);
            output.write(body);
        }
        return bytes.toByteArray();
    }

    private static void reject(StreamFrameCodec codec, byte[] bytes) throws Exception {
        try {
            codec.read(new ByteArrayInputStream(bytes));
            throw new AssertionError("Invalid frame accepted");
        } catch (IOException expected) {
        }
    }

    private static void rejectIdentity(String message, Runnable action) {
        try {
            action.run();
            throw new AssertionError("Invalid identity accepted: " + message);
        } catch (IllegalArgumentException expected) {
            assertTrue(message.equals(expected.getMessage()), "Identity rejection changed: " + expected.getMessage());
        }
    }

    private static void checkNodeIdValidation() {
        String source = "a".repeat(64), destination = "b".repeat(64), relay = "c".repeat(64);
        var requirements = RouteRequirements.TEXT;
        byte[] key = { 1 };
        byte[] nonce = new byte[32];
        byte[] signature = new byte[64];
        var optional = new Packet(PacketType.PING, source, null, "test", 0, null, 0, null);
        assertTrue(optional.destinationId() == null && optional.path().isEmpty(), "Optional packet fields changed");
        assertTrue(new HelloPayload(source, key, nonce, key).nodeId().equals(source), "Canonical hello ID rejected");
        assertTrue(new AuthPayload(source, signature).signerNodeId().equals(source), "Canonical signer ID rejected");
        assertTrue(new PeerAnnouncePayload(source, key, null, "127.0.0.1", 1, 1, signature).nodeId().equals(source),
                "Canonical announcement ID rejected");
        assertTrue(new RouteRequestPayload("test", source, destination, 2, List.of(source, relay), requirements).path()
                .equals(List.of(source, relay)), "Canonical route request rejected");
        assertTrue(new RouteReplyPayload("test", source, destination, List.of(source, relay, destination), requirements)
                .path().equals(List.of(source, relay, destination)), "Canonical route reply rejected");
        assertTrue(new RouteRequirements(0, List.of(relay)).excludedNodes().equals(List.of(relay)),
                "Canonical excluded node rejected");
        rejectIdentity("Invalid packet identity",
                () -> new Packet(PacketType.PING, null, destination, "test", 0, List.of(), 0, null));
        rejectIdentity("Invalid node ID", () -> new HelloPayload(null, key, nonce, key));
        rejectIdentity("Invalid signer node ID", () -> new AuthPayload(null, signature));
        rejectIdentity("Invalid node ID", () -> new PeerAnnouncePayload(null, key, null, "127.0.0.1", 1, 1, signature));
        for (String invalid : List.of("", "a".repeat(63), "a".repeat(65), "A".repeat(64), "g".repeat(64),
                "０".repeat(64), "a".repeat(63) + "\n", " " + "a".repeat(63))) {
            rejectIdentity("Invalid packet identity",
                    () -> new Packet(PacketType.PING, invalid, destination, "test", 0, List.of(), 0, null));
            rejectIdentity("Invalid packet identity",
                    () -> new Packet(PacketType.PING, source, invalid, "test", 0, List.of(), 0, null));
            rejectIdentity("Invalid packet path",
                    () -> new Packet(PacketType.PING, source, destination, "test", 0, List.of(invalid), 0, null));
            rejectIdentity("Invalid node ID", () -> new HelloPayload(invalid, key, nonce, key));
            rejectIdentity("Invalid signer node ID", () -> new AuthPayload(invalid, signature));
            rejectIdentity("Invalid node ID",
                    () -> new PeerAnnouncePayload(invalid, key, null, "127.0.0.1", 1, 1, signature));
            rejectIdentity("Invalid origin ID",
                    () -> new RouteRequestPayload("test", invalid, destination, 2, List.of(invalid), requirements));
            rejectIdentity("Invalid destination ID",
                    () -> new RouteRequestPayload("test", source, invalid, 2, List.of(source), requirements));
            rejectIdentity("Path contains invalid node ID", () -> new RouteRequestPayload("test", source, destination,
                    2, List.of(source, invalid), requirements));
            rejectIdentity("Invalid origin ID", () -> new RouteReplyPayload("test", invalid, destination,
                    List.of(invalid, destination), requirements));
            rejectIdentity("Invalid destination ID",
                    () -> new RouteReplyPayload("test", source, invalid, List.of(source, invalid), requirements));
            rejectIdentity("Path contains invalid node ID", () -> new RouteReplyPayload("test", source, destination,
                    List.of(source, invalid, destination), requirements));
            rejectIdentity("Invalid excluded nodes", () -> new RouteRequirements(0, List.of(invalid)));
        }
    }

    private static void checkUuidValidation() {
        String canonical = "abcdef01-2345-6789-abcd-ef0123456789";
        for (String valid : List.of(canonical, "00000000-0000-0000-0000-000000000000",
                "ffffffff-ffff-ffff-ffff-ffffffffffff", UUID.randomUUID().toString())) {
            assertTrue(CanonicalUuid.matchesParsed(valid) && CanonicalUuid.isValid(valid), "Canonical UUID rejected");
            assertTrue(new DataPayload(valid, new byte[] { 1 }, new byte[64]).messageId().equals(valid),
                    "Canonical message UUID rejected");
            assertTrue(new FileChunkPayload(valid, 1, 0, new byte[1 + FileManifest.CHUNK_OVERHEAD]).transferId()
                    .equals(valid), "Canonical chunk UUID rejected");
            assertTrue(new FileProofPayload(valid, 1, 0, new byte[32]).transferId().equals(valid),
                    "Canonical proof UUID rejected");
        }
        assertTrue(!CanonicalUuid.isValid(null), "Absent UUID accepted");
        rejectIdentity("Invalid message UUID", () -> new DataPayload(null, new byte[] { 1 }, new byte[64]));
        rejectIdentity("Invalid file chunk",
                () -> new FileChunkPayload(null, 1, 0, new byte[1 + FileManifest.CHUNK_OVERHEAD]));
        rejectIdentity("Invalid file proof", () -> new FileProofPayload(null, 1, 0, new byte[32]));
        for (String invalid : List.of("", "1-1-1-1-1", "ABCDEF01-2345-6789-ABCD-EF0123456789",
                "abcdef01-2345-6789-abcd-ef012345678g", canonical + " ", " " + canonical,
                "０bcdef01-2345-6789-abcd-ef0123456789", canonical.replace("-", ""))) {
            assertTrue(!CanonicalUuid.isValid(invalid), "Non-canonical UUID accepted");
            String parseError = null;
            try {
                assertTrue(!UUID.fromString(invalid).toString().equals(invalid), "Invalid fixture is canonical");
            } catch (IllegalArgumentException expected) {
                parseError = expected.getMessage();
            }
            if (parseError == null) {
                assertTrue(!CanonicalUuid.matchesParsed(invalid), "Parsed non-canonical UUID accepted");
            } else {
                rejectIdentity(parseError, () -> CanonicalUuid.matchesParsed(invalid));
            }
            rejectIdentity(parseError == null ? "Invalid message UUID" : parseError,
                    () -> new DataPayload(invalid, new byte[] { 1 }, new byte[64]));
            rejectIdentity(parseError == null ? "Invalid file chunk" : parseError,
                    () -> new FileChunkPayload(invalid, 1, 0, new byte[1 + FileManifest.CHUNK_OVERHEAD]));
            rejectIdentity(parseError == null ? "Invalid file proof" : parseError,
                    () -> new FileProofPayload(invalid, 1, 0, new byte[32]));
            rejectIdentity("Invalid file attempt", () -> new FileRouteRefusal.Attempt(invalid, PacketType.FILE_CHUNK,
                    canonical, 1, 0, List.of("a".repeat(64), "b".repeat(64))));
        }
    }

    @Test
    void rejectsInvalidFramesAndPreservesNetworkSettings(@TempDir Path settingsRoot) throws Exception {
        checkUuidValidation();
        checkNodeIdValidation();
        var statistics = new NetworkStatistics();
        var codec = new StreamFrameCodec(statistics);
        var mapper = JsonDecoding.createMapper();
        var packet = new Packet(PacketType.PING, "a".repeat(64), "b".repeat(64), "test", 0, List.of(), 0,
                mapper.createObjectNode());
        byte[] valid = mapper.writeValueAsBytes(packet);
        byte[] expectedFrame = frame(valid);
        var encoded = new ByteArrayOutputStream();
        assertTrue(codec.write(encoded, packet) == expectedFrame.length, "Wire byte count changed");
        assertTrue(Arrays.equals(encoded.toByteArray(), expectedFrame), "Wire bytes changed");
        assertTrue(codec.write(encoded, packet, size -> false) == 0, "Denied write returned bytes");
        assertTrue(Arrays.equals(encoded.toByteArray(), expectedFrame), "Denied write emitted bytes");
        assertTrue(statistics.snapshot().sentFrames() == 1 && statistics.snapshot().sentBytes() == expectedFrame.length,
                "Sent frame accounting changed");
        var concatenated = new ByteArrayOutputStream();
        concatenated.write(expectedFrame);
        concatenated.write(expectedFrame);
        var input = new ByteArrayInputStream(concatenated.toByteArray()) {

            @Override
            public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 1));
            }
        };
        assertTrue(codec.read(input).equals(packet), "Fragmented frame changed");
        assertTrue(codec.read(input).equals(packet), "Adjacent frame changed");
        assertTrue(codec.read(input) == null, "Frame boundary changed");
        assertTrue(
                statistics.snapshot().receivedFrames() == 2
                        && statistics.snapshot().receivedBytes() == 2L * expectedFrame.length,
                "Received frame accounting changed");
        assertTrue(codec.read(new ByteArrayInputStream(new byte[0])) == null, "EOF changed");
        reject(codec, new byte[] { 0, 0, 0, 0 });
        reject(codec, new byte[] { -1, -1, -1, -1 });
        reject(codec, new byte[] { 0, 16, 0, 1 });
        reject(codec, new byte[] { 0, 0 });
        reject(codec, new byte[] { 0, 0, 0, 2, 123 });
        reject(codec, frame("null".getBytes(StandardCharsets.UTF_8)));
        reject(codec, frame((new String(valid, StandardCharsets.UTF_8) + " {}").getBytes(StandardCharsets.UTF_8)));
        String duplicate = new String(valid, StandardCharsets.UTF_8).replaceFirst("\\{", "{\\\"type\\\":\\\"PING\\\",");
        reject(codec, frame(duplicate.getBytes(StandardCharsets.UTF_8)));
        String unknown = new String(valid, StandardCharsets.UTF_8).replaceFirst("\\{", "{\\\"unknown\\\":true,");
        reject(codec, frame(unknown.getBytes(StandardCharsets.UTF_8)));
        ObjectNode malformedIdentity = mapper.valueToTree(packet);
        malformedIdentity.put("sourceId", "A".repeat(64));
        reject(codec, frame(mapper.writeValueAsBytes(malformedIdentity)));
        malformedIdentity.put("sourceId", packet.sourceId()).put("destinationId", "b".repeat(63));
        reject(codec, frame(mapper.writeValueAsBytes(malformedIdentity)));
        malformedIdentity.put("destinationId", packet.destinationId()).putArray("path").add("g".repeat(64));
        reject(codec, frame(mapper.writeValueAsBytes(malformedIdentity)));
        var payload = mapper.createObjectNode().put("ciphertext", "AA==").put("unknown", true);
        try {
            JsonDecoding.tree(mapper, payload, TypingPayload.class);
            throw new AssertionError("Unknown payload property accepted");
        } catch (IOException expected) {
        }
        var denied = new ByteArrayInputStream(frame(valid));
        try {
            codec.read(denied, bytes -> false);
            throw new AssertionError("Denied frame accepted");
        } catch (IOException expected) {
            assertTrue(denied.available() == valid.length, "Body read before admission");
        }
        var loopback4 = InetAddress.getByName("127.0.0.1");
        var loopback6 = InetAddress.getByName("::1");
        assertTrue(NetworkAddresses.isLocalListener(loopback4, 57725, null, 57725), "IPv4 own listener");
        assertTrue(NetworkAddresses.isLocalListener(loopback6, 57725, null, 57725), "IPv6 own listener");
        assertTrue(!NetworkAddresses.isLocalListener(loopback4, 57726, null, 57725), "Another local profile");
        assertTrue(!NetworkAddresses.isLocalListener(loopback4, 57725, loopback6, 57725), "Different explicit bind");
        assertTrue(NetworkAddresses.isLocalListener(loopback6, 57725, loopback6, 57725), "Matching explicit bind");
        for (var iface : NetworkInterface.networkInterfaces().toList()) {
            for (var address : iface.inetAddresses().toList()) {
                assertTrue(NetworkAddresses.isLocalListener(address, 57725, null, 57725), "Local interface listener");
                assertTrue(!NetworkAddresses.isLocalListener(address, 57726, null, 57725), "Other local port");
            }
        }
        try (var own = new ServerSocket(0, 8, loopback4);
                var other = new ServerSocket(0, 8, loopback4);
                var tcp = new NettyTransport(0, loopback4, codec, p -> {
                }, e -> {
                }, c -> {
                }, 1000, ep -> !NetworkAddresses.isLocalListener(ep.getAddress(), ep.getPort(), null,
                        own.getLocalPort()))) {
            try {
                tcp.connect("127.0.0.1", own.getLocalPort(), _ -> {
                }, 1000).close();
                throw new AssertionError("Own listener was dialed");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().startsWith("No permitted endpoint"), "Unexpected rejection");
            }
            other.setSoTimeout(2000);
            try (var connected = tcp.connect("127.0.0.1", other.getLocalPort(), _ -> {
            }, 1000); var accepted = other.accept()) {
                assertTrue(connected.isOpen() && accepted.isConnected(), "Other profile connection was rejected");
            }
        }
        try {
            var database = new DatabaseManager(settingsRoot.resolve("sencentra.db"));
            database.initialize();
            var settings = new SettingsStorage(database);
            var defaults = NetworkPreferences.defaults();
            assertTrue(NetworkPreferences.load(settings).equals(defaults), "network defaults");
            var saved = new NetworkPreferences(57726, "::1", "localhost");
            saved.save(settings);
            var loaded = NetworkPreferences.load(new SettingsStorage(database));
            assertTrue(loaded.equals(saved), "network settings persisted");
            assertTrue(loaded.override(57727, null, null).port() == 57727
                    && loaded.override(57727, null, null).bindHost().equals("::1"), "explicit port override");
            assertTrue(defaults.override(57728, "127.0.0.1", null).advertisedHost() == null,
                    "default recovery override");
            try {
                new NetworkPreferences(0, null, null);
                throw new AssertionError("Invalid port accepted");
            } catch (IllegalArgumentException expected) {
            }
            try {
                new NetworkPreferences(57725, "bad host", null);
                throw new AssertionError("Invalid address accepted");
            } catch (IllegalArgumentException expected) {
            }
            settings.saveSetting("network_startup_v1", "broken");
            try {
                NetworkPreferences.load(settings);
                throw new AssertionError("Malformed preferences accepted");
            } catch (SQLException expected) {
            }
            defaults.save(settings);
            assertTrue(NetworkPreferences.load(settings).equals(defaults), "network defaults restored");
        } finally {
            try (var files = Files.walk(settingsRoot)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(file);
            }
        }
    }
}
