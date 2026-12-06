package io.github.q7nm.sencentra;

import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.RouteRequirements;
import io.github.q7nm.sencentra.routing.*;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;
import java.nio.file.*;
import java.util.*;

public final class TextRelayCheck {

        private static final String A = "a".repeat(64), B = "b".repeat(64), R = "c".repeat(64), S = "d".repeat(64);

        private static void check(boolean value, String message) {
                if (!value)
                        throw new AssertionError(message);
        }

        public static void main(String[] args) throws Exception {
                var policy = new RelayPolicy(1024);
                policy.setContacts(A::equals);
                check(policy.allows(R, RouteRequirements.TEXT, A), "Default text policy");
                policy.setTextPolicy(new RelayPolicy.TextPolicy(true, true, 0));
                check(policy.allows(R, RouteRequirements.TEXT, A) && !policy.allows(R, RouteRequirements.TEXT, B),
                                "Contact discovery");
                check(policy.admitText(PacketType.DATA, A, B, 123) && !policy.admitText(PacketType.DATA, B, A, 123),
                                "Contact data direction");
                check(policy.admitText(PacketType.DELIVERY_ACK, B, A, 123), "Reverse acknowledgement");
                policy.setTextPolicy(new RelayPolicy.TextPolicy(true, false, 128 * 1024));
                for (int i = 0; i < 2; i++)
                        check(policy.admitText(PacketType.DATA, A, B, 1024 * 1024), "Burst admission");
                check(!policy.admitText(PacketType.DATA, A, B, 1024 * 1024), "Rate limit");
                policy.setTextPolicy(new RelayPolicy.TextPolicy(false, false, 0));
                check(!policy.allows(R, RouteRequirements.TEXT, A) && !policy.admitText(PacketType.DATA, A, B, 1),
                                "Disabled text");
                check(policy.allows(R, new RouteRequirements(100, List.of()), A), "Independent file route policy");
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
                check(table.findRoutes(B).equals(List.of(second)), "Excluded cached route");
                check(table.findRoutes(R).equals(List.of(endpoint)), "Endpoint wrongly excluded");
                check(!table.addRoute(first), "Excluded route re-added");
                var request = policy.withAvoided(RouteRequirements.TEXT, A, B);
                check(request.excludedNodes().equals(List.of(R)) && !request.permitsPath(first.path())
                                && request.permitsPath(second.path()) && !request.permitsRelay(R, 1000),
                                "Text route exclusions");
                check(policy.withAvoided(RouteRequirements.TEXT, A, R).excludedNodes().isEmpty(),
                                "Excluded endpoint in discovery");
                Path root = Files.createTempDirectory("sencentra-text-relay-");
                try {
                        var database = new DatabaseManager(root.resolve("sencentra.db"));
                        database.initialize();
                        var relay = new RelayStorage(database, new SettingsStorage(database));
                        relay.setLimits(16 * 1024 * 1024, 8 * 1024 * 1024);
                        relay.setMessageAdmission(policy::allowsText);
                        policy.setTextPolicy(RelayPolicy.TextPolicy.defaults());
                        var reservation = relay.reserve(A, B, RelayStorage.Kind.MESSAGE, 3, 60000).orElseThrow();
                        policy.setTextPolicy(new RelayPolicy.TextPolicy(false, false, 0));
                        check(relay.reserve(A, B, RelayStorage.Kind.MESSAGE, 3, 60000).isEmpty(),
                                        "Disabled offline storage");
                        check(relay.append(A, reservation.id(), 0, new byte[] { 1, 2, 3 })
                                        && relay.commit(A, reservation.id()), "Existing storage obligation destroyed");
                        check(relay.reserve(A, B, RelayStorage.Kind.FILE, 3, 60000).isPresent(),
                                        "File storage wrongly disabled");
                        policy.setTextPolicy(new RelayPolicy.TextPolicy(true, true, 0));
                        check(relay.reserve(B, A, RelayStorage.Kind.MESSAGE, 3, 60000).isEmpty()
                                        && relay.reserve(A, B, RelayStorage.Kind.MESSAGE, 3, 60000).isPresent(),
                                        "Offline contact policy");
                } finally {
                        try (var paths = Files.walk(root)) {
                                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(p);
                        }
                }
                System.out.println(
                                "Sencentra text relay policy, rate budget, route exclusions and storage obligation checks passed");
        }
}
