package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.RouteRequirements;
import io.github.q7nm.sencentra.routing.RelayPolicy;
import io.github.q7nm.sencentra.routing.Route;
import io.github.q7nm.sencentra.routing.RoutingTable;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

@Tag("component")
@Tag("text-relay")
@Timeout(180)
final class TextRelayTest {

    private static final String A = "a".repeat(64), B = "b".repeat(64), R = "c".repeat(64), S = "d".repeat(64);

    @Test
    void enforcesRelayPolicyAndPersistence(@TempDir Path root) throws Exception {
        var policy = new RelayPolicy(1024);
        policy.setContacts(A::equals);
        assertTrue(policy.allows(R, RouteRequirements.TEXT, A), "Default text policy");
        policy.setTextPolicy(new RelayPolicy.TextPolicy(true, true, 0));
        assertTrue(policy.allows(R, RouteRequirements.TEXT, A) && !policy.allows(R, RouteRequirements.TEXT, B),
                "Contact discovery");
        assertTrue(policy.admitText(PacketType.DATA, A, B, 123) && !policy.admitText(PacketType.DATA, B, A, 123),
                "Contact data direction");
        assertTrue(policy.admitText(PacketType.DELIVERY_ACK, B, A, 123), "Reverse acknowledgement");
        policy.setTextPolicy(new RelayPolicy.TextPolicy(true, false, 128 * 1024));
        for (int i = 0; i < 2; i++)
            assertTrue(policy.admitText(PacketType.DATA, A, B, 1024 * 1024), "Burst admission");
        assertTrue(!policy.admitText(PacketType.DATA, A, B, 1024 * 1024), "Rate limit");
        policy.setTextPolicy(new RelayPolicy.TextPolicy(false, false, 0));
        assertTrue(!policy.allows(R, RouteRequirements.TEXT, A) && !policy.admitText(PacketType.DATA, A, B, 1),
                "Disabled text");
        assertTrue(policy.allows(R, new RouteRequirements(100, List.of()), A), "Independent file route policy");
        long now = System.currentTimeMillis();
        var table = new RoutingTable(A, new NetworkStatistics());
        table.setPathPolicy(policy::permitsPath);
        var first = new Route(B, R, List.of(A, R, B), 2, now, now + 60000);
        var second = new Route(B, S, List.of(A, S, B), 2, now, now + 60000);
        var endpoint = new Route(R, R, List.of(A, R), 1, now, now + 60000);
        table.addRoute(first);
        table.addRoute(second);
        table.addRoute(endpoint);
        policy.setAvoidedNodes(Set.of(R));
        assertTrue(table.findRoutes(B).equals(List.of(second)), "Excluded cached route");
        assertTrue(table.findRoutes(R).equals(List.of(endpoint)), "Endpoint wrongly excluded");
        assertTrue(!table.addRoute(first), "Excluded route re-added");
        var request = policy.withAvoided(RouteRequirements.TEXT, A, B);
        assertTrue(
                request.excludedNodes().equals(List.of(R)) && !request.permitsPath(first.path())
                        && request.permitsPath(second.path()) && !request.permitsRelay(R, 1000),
                "Text route exclusions");
        assertTrue(policy.withAvoided(RouteRequirements.TEXT, A, R).excludedNodes().isEmpty(),
                "Excluded endpoint in discovery");
        try {
            var database = new DatabaseManager(root.resolve("sencentra.db"));
            database.initialize();
            var relay = new RelayStorage(database, new SettingsStorage(database));
            relay.setLimits(16 * 1024 * 1024, 8 * 1024 * 1024);
            relay.setMessageAdmission(policy::allowsText);
            policy.setTextPolicy(RelayPolicy.TextPolicy.defaults());
            var reservation = relay.reserve(A, B, RelayStorage.Kind.MESSAGE, 3, 60000, UUID.randomUUID().toString())
                    .orElseThrow();
            policy.setTextPolicy(new RelayPolicy.TextPolicy(false, false, 0));
            assertTrue(relay.reserve(A, B, RelayStorage.Kind.MESSAGE, 3, 60000, UUID.randomUUID().toString()).isEmpty(),
                    "Disabled offline storage");
            assertTrue(
                    relay.append(A, reservation.id(), 0, new byte[] { 1, 2, 3 })
                            && relay.commit(A, reservation.id(), "c".repeat(64)),
                    "Existing storage obligation destroyed");
            assertTrue(relay.reserve(A, B, RelayStorage.Kind.FILE, 3, 60000, UUID.randomUUID().toString()).isPresent(),
                    "File storage wrongly disabled");
            policy.setTextPolicy(new RelayPolicy.TextPolicy(true, true, 0));
            assertTrue(relay.reserve(B, A, RelayStorage.Kind.MESSAGE, 3, 60000, UUID.randomUUID().toString()).isEmpty()
                    && relay.reserve(A, B, RelayStorage.Kind.MESSAGE, 3, 60000, UUID.randomUUID().toString())
                            .isPresent(),
                    "Offline contact policy");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(p);
            }
        }
    }
}
