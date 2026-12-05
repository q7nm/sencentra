package io.github.q7nm.sencentra.messaging.typing;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.concurrent.ShutdownWait;
import io.github.q7nm.sencentra.protocol.JsonDecoding;

import tools.jackson.databind.ObjectMapper;

import io.github.q7nm.sencentra.app.privacy.PrivacyService;
import io.github.q7nm.sencentra.messaging.MessagingService.E2ESessionAccess;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.messaging.TypingPayload;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.security.session.EncryptionService;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public final class TypingService implements AutoCloseable {

    private static final long REFRESH_MILLIS = 2_000;
    private static final long MIN_START_MILLIS = 500;
    private static final int MAX_OUTGOING_PEERS = 1024;

    private record Sent(boolean active, long timestamp) {
    }

    private final String localId;
    private final E2ESessionAccess sessions;
    private final DataRoutingService routing;
    private final ObjectMapper mapper;
    private final EncryptionService encryption = new EncryptionService();
    private final TypingState state = new TypingState();
    private final Map<String, Sent> outgoing = new HashMap<>();
    private final Runnable changed;
    private final ThreadPoolExecutor sender = new ThreadPoolExecutor(1, 1, 0,
            TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32),
            task -> ShutdownWait.newWorker(task, "sencentra-typing"));
    private volatile boolean closed;
    private volatile PrivacyService privacy;

    public void setPrivacy(PrivacyService value) {
        privacy = Objects.requireNonNull(value);
    }

    private boolean maySend(String peer) {
        return privacy == null || privacy.typingAllowed(peer);
    }

    private boolean mayReceive(String peer) {
        return privacy == null || privacy.incomingAllowed(peer);
    }

    public TypingService(String localId, E2ESessionAccess sessions, DataRoutingService routing,
            ObjectMapper mapper, Runnable changed) {
        this.localId = Objects.requireNonNull(localId);
        this.sessions = Objects.requireNonNull(sessions);
        this.routing = Objects.requireNonNull(routing);
        this.mapper = Objects.requireNonNull(mapper);
        this.changed = Objects.requireNonNull(changed);
    }

    public synchronized CompletableFuture<Boolean> setTyping(String peerId, boolean active) {
        if (peerId == null || !NodeIdentity.isCanonicalId(peerId) || localId.equals(peerId)) {
            throw new IllegalArgumentException("Invalid typing recipient");
        }
        if (closed || !maySend(peerId) || !sessions.hasSession(peerId)) {
            return CompletableFuture.completedFuture(false);
        }

        long now = System.currentTimeMillis();
        outgoing.entrySet().removeIf(entry -> entry.getValue().timestamp() <= now - TypingState.TTL_MILLIS);
        Sent old = outgoing.get(peerId);
        if ((!active && (old == null || !old.active()))
                || (active && old != null && now - old.timestamp() < (old.active() ? REFRESH_MILLIS : MIN_START_MILLIS))
                || (old == null && outgoing.size() >= MAX_OUTGOING_PEERS)) {
            return CompletableFuture.completedFuture(false);
        }

        long timestamp = old == null ? now : Math.max(now, old.timestamp() + 1);
        Sent next = new Sent(active, timestamp);
        var result = new CompletableFuture<Boolean>();
        outgoing.put(peerId, next);
        try {
            sender.execute(() -> {
                boolean sent = false;
                try {
                    if (!closed && maySend(peerId) && System.currentTimeMillis() - timestamp < TypingState.TTL_MILLIS) {
                        var keys = sessions.findSession(peerId);
                        if (keys.isPresent()) {
                            String requestId = UUID.randomUUID().toString();
                            byte[] encrypted;
                            try (var snapshot = keys.get()) {
                                byte[] plaintext = ByteBuffer.allocate(9).putLong(timestamp)
                                        .put((byte) (active ? 1 : 0)).array();
                                encrypted = encryption.encrypt(snapshot, "typing:" + requestId,
                                        localId, peerId, plaintext);
                            }
                            routing.sendRoutedPacket(new Packet(PacketType.TYPING, localId, peerId,
                                    requestId, 0, List.of(), 0,
                                    mapper.valueToTree(new TypingPayload(encrypted))));
                            sent = true;
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (!sent) {
                        synchronized (this) {
                            outgoing.remove(peerId, next);
                        }
                    }
                    result.complete(sent);
                }
            });
        } catch (RejectedExecutionException exception) {
            outgoing.remove(peerId, next);
            result.complete(false);
        }
        return result;
    }

    public synchronized void receive(Packet packet) {
        if (closed || packet.type() != PacketType.TYPING || !localId.equals(packet.destinationId())
                || localId.equals(packet.sourceId()))
            return;
        try {
            String requestId = packet.requestId();
            if (requestId == null || !CanonicalUuid.matchesParsed(requestId))
                return;
            var keys = sessions.findSession(packet.sourceId());
            if (keys.isEmpty())
                return;
            byte[] plaintext;
            try (var snapshot = keys.get()) {
                var payload = JsonDecoding.tree(mapper, packet.payload(), TypingPayload.class);
                plaintext = encryption.decrypt(snapshot, "typing:" + requestId,
                        packet.sourceId(), localId, payload.ciphertext());
            }
            if (plaintext.length != 9)
                return;
            ByteBuffer data = ByteBuffer.wrap(plaintext);
            long timestamp = data.getLong();
            byte flag = data.get();
            if (flag != 0 && flag != 1)
                return;
            if (!closed && mayReceive(packet.sourceId())
                    && state.receive(packet.sourceId(), timestamp, flag == 1, System.currentTimeMillis())) {
                changed.run();
            }
        } catch (Exception ignored) {
        }
    }

    public Set<String> activePeers() {
        return state.activePeers(System.currentTimeMillis()).stream().filter(this::mayReceive)
                .collect(Collectors.toUnmodifiableSet());
    }

    public void expire() {
        if (!closed && state.expire(System.currentTimeMillis()))
            changed.run();
    }

    public synchronized void clearPeer(String peerId) {
        outgoing.remove(peerId);
        if (state.clearPeer(peerId))
            changed.run();
    }

    @Override
    public synchronized void close() {
        closed = true;
        outgoing.clear();
        state.clear();
        sender.shutdown();
    }

    public boolean awaitTermination(long millis) throws InterruptedException {
        return sender.awaitTermination(millis, TimeUnit.MILLISECONDS);
    }
}
