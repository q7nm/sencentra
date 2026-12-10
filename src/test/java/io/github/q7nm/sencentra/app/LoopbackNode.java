package io.github.q7nm.sencentra.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

final class LoopbackNode implements AutoCloseable {

    static final String HOST = "127.0.0.1";
    static final String PASSWORD = "sencentra-integration-test-password";
    static final long MIB = 1024L * 1024;
    private static final Duration WAIT = Duration.ofSeconds(150);

    @FunctionalInterface
    interface Observation<T> {

        T read() throws Exception;
    }

    final Path profileDirectory;
    final DatabaseManager database;
    private final String advertisedHost;
    private final int port;
    private @Nullable ProfileAccess access;
    private @Nullable NodeRuntime runtime;
    private @Nullable String identity;
    private final String password;

    LoopbackNode(Path directory, String name) throws Exception {
        this(directory, name, HOST);
    }

    LoopbackNode(Path directory, String name, String advertisedHost) throws Exception {
        this(directory, name, advertisedHost, PASSWORD);
    }

    LoopbackNode(Path directory, String name, String advertisedHost, String password) throws Exception {
        this.password = password;
        profileDirectory = directory.resolve(name);
        database = new DatabaseManager(profileDirectory.resolve("sencentra.db"));
        this.advertisedHost = advertisedHost;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            port = socket.getLocalPort();
        }
        start();
    }

    void start() throws Exception {
        ProfileAccess opened = ProfileAccess.open(profileDirectory);
        try {
            boolean create = opened.needsCreation();
            database.initialize();
            new SettingsStorage(database).saveSetting("lan_discovery_enabled", "false");
            var node = opened.createRuntime(password.toCharArray(), create ? password.toCharArray() : null, true, port,
                    HOST, advertisedHost);
            opened.startRuntime();
            if (identity != null)
                assertEquals(identity, node.getNodeId(), "Identity changed after opening the profile");
            identity = node.getNodeId();
            access = opened;
            runtime = node;
        } catch (Exception | Error failure) {
            try {
                opened.close();
            } catch (Exception | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    @Override
    public void close() throws Exception {
        var opened = access;
        access = null;
        runtime = null;
        if (opened != null)
            opened.close();
    }

    void restart() throws Exception {
        close();
        start();
    }

    String id() {
        return Objects.requireNonNull(identity);
    }

    NodeRuntime node() {
        return Objects.requireNonNull(runtime);
    }

    void connect(LoopbackNode peer) throws Exception {
        node().connect(HOST, peer.port);
        await("Authenticated loopback connection",
                () -> node().isConnected(peer.id()) && peer.node().isConnected(id()));
    }

    void awaitKey(LoopbackNode peer) throws Exception {
        await("Peer offline key",
                () -> count("SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", peer.id()) == 1);
    }

    ChatService chat() {
        return node().getChatService();
    }

    FileOperations files() {
        return node().getFileOperations();
    }

    String send(LoopbackNode peer, String text) throws Exception {
        return result(chat().sendMessage(peer.id(), text));
    }

    String reply(LoopbackNode peer, String parent, String text) throws Exception {
        return result(chat().sendMessage(peer.id(), text, parent));
    }

    void status(String message, String status) throws Exception {
        await("Message " + status,
                () -> status.equals(text("SELECT status FROM messages WHERE message_id=?", message)));
    }

    ConversationMessage message(LoopbackNode peer, String message) throws Exception {
        return chat().getConversationHistoryPrefix(peer.id(), 100).stream()
                .filter(row -> row.messageId().equals(message)).findFirst().orElseThrow();
    }

    FileOffer offer(String id) throws Exception {
        return node().getFileTransfers().list(100, 0).stream().filter(file -> file.manifest().transferId().equals(id))
                .findFirst().orElseThrow();
    }

    void stored(String message) throws Exception {
        await("Durable offline placement",
                () -> "STORED".equals(text("SELECT state FROM offline_placements WHERE message_id=?", message)));
    }

    String text(String sql, String... args) throws SQLException {
        var values = column(sql, String.class, args);
        return values.isEmpty() ? "" : values.getFirst();
    }

    long count(String sql, String... args) throws SQLException {
        var values = column(sql, Long.class, args);
        return values.isEmpty() ? 0 : values.getFirst();
    }

    <T> List<T> column(String sql, Class<T> type, String... args) throws SQLException {
        var values = new ArrayList<T>();
        try (var connection = database.getConnection(); var query = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++)
                query.setString(i + 1, args[i]);
            try (var rows = query.executeQuery()) {
                while (rows.next())
                    values.add(rows.getObject(1, type));
            }
        }
        return values;
    }

    static <T> T result(CompletionStage<T> operation) throws Exception {
        return operation.toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    static void await(String description, Observation<Boolean> observation) throws Exception {
        awaitValue(description, observation, Boolean.TRUE::equals);
    }

    static <T> T awaitValue(String description, Observation<T> observation, Predicate<T> ready) throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        T last;
        do {
            last = observation.read();
            if (ready.test(last))
                return last;
            Thread.sleep(50);
        } while (System.nanoTime() - deadline < 0);
        return fail(description + ", last observed: " + last);
    }

    static void relay(LoopbackNode a, LoopbackNode relay, LoopbackNode b) throws Exception {
        a.connect(relay);
        b.connect(relay);
        a.awaitKey(b);
        b.awaitKey(a);
    }

    static String deliver(LoopbackNode sender, LoopbackNode recipient, String text) throws Exception {
        String id = sender.send(recipient, text);
        recipient.status(id, "RECEIVED");
        sender.status(id, "DELIVERED");
        assertEquals(text, recipient.message(sender, id).text());
        return id;
    }

    static long countMessage(LoopbackNode node, String id) throws Exception {
        return node.count("SELECT COUNT(*) FROM messages WHERE message_id=?", id);
    }

    static void assertNoTraffic(LoopbackNode... nodes) throws Exception {
        for (var node : nodes) {
            assertEquals(0, node.count("SELECT COUNT(*) FROM messages"));
            assertEquals(0, node.count("SELECT COUNT(*) FROM relay_reservations"));
        }
    }

    static Set<@NonNull String> controls(LoopbackNode sender, LoopbackNode recipient) throws Exception {
        return Set.copyOf(sender.column("""
                SELECT message_id FROM messages WHERE control=1 AND source_id=? AND destination_id=?
                """, String.class, sender.id(), recipient.id()));
    }

    static String newControl(LoopbackNode sender, LoopbackNode recipient, Set<@NonNull String> before)
            throws Exception {
        return awaitValue("New durable control", () -> {
            var next = new HashSet<>(controls(sender, recipient));
            next.removeAll(before);
            return next;
        }, next -> !next.isEmpty()).iterator().next();
    }

    static void cleared(LoopbackNode node, String id) throws Exception {
        assertEquals(1,
                node.count(
                        """
                                SELECT COUNT(*) FROM messages WHERE message_id=? AND local_payload IS NULL AND length(encrypted_payload)=0
                                """,
                        id));
    }
}
