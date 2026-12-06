package io.github.q7nm.sencentra.app.profile;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.app.privacy.PrivacyService;
import io.github.q7nm.sencentra.concurrent.ShutdownWait;
import io.github.q7nm.sencentra.protocol.JsonDecoding;

import tools.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.MessagingService.E2ESessionAccess;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.ProfilePayload;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.storage.directory.ContactStorage;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

public final class ProfileExchange implements AutoCloseable {

    private static final long REQUEST_TTL = TimeUnit.SECONDS.toNanos(30);
    private static final long PEER_INTERVAL = TimeUnit.SECONDS.toNanos(5);
    private static final int MAX_PENDING = 16, MAX_RECENT = 256;
    private static final int MAX_REPLIES = 12;
    private static final long REPLY_WINDOW = TimeUnit.SECONDS.toNanos(10);

    private record Pending(String id, long time, CompletableFuture<Optional<ProfileDetails>> future) {
    }

    private final NodeIdentity identity;
    private final ProfileService profile;
    private final ContactStorage contacts;
    private final PeerStorage peers;
    private final E2ESessionAccess sessions;
    private final DataRoutingService routing;
    private final ObjectMapper mapper;
    private final Runnable changed;
    private final EncryptionService encryption = new EncryptionService();
    private final MessageSignatureService signatures = new MessageSignatureService();
    private final Map<String, Pending> pending = new HashMap<>();
    private final ProfileCache cache = new ProfileCache(256, 8192);
    private final ProfileCacheStorage storage;
    private final Object persistenceLock = new Object();
    private final LinkedHashSet<String> persisted = new LinkedHashSet<>();
    private final Map<String, Long> recent = new HashMap<>();
    private final Map<String, Long> requested = new HashMap<>();
    private final ArrayDeque<Long> replies = new ArrayDeque<>();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32), task -> ShutdownWait.newWorker(task, "sencentra-profile-exchange"));
    private volatile boolean closed;
    private volatile PrivacyService privacy;

    public void setPrivacy(PrivacyService value) {
        privacy = Objects.requireNonNull(value);
        try {
            var saved = storage.load(value::isBlocked);
            for (var entry : saved.entrySet()) {
                cache.update(entry.getKey(), Optional.of(entry.getValue()));
                persisted.add(entry.getKey());
            }
        } catch (Exception error) {
            System.err.println("[sencentra] Remote profile cache could not be loaded");
        }
    }

    private boolean blocked(String peer) {
        return privacy != null && privacy.isBlocked(peer);
    }

    public ProfileExchange(NodeIdentity identity, ProfileService profile, ContactStorage contacts, PeerStorage peers,
            E2ESessionAccess sessions, DataRoutingService routing, ObjectMapper mapper, ProfileCacheStorage storage,
            Runnable changed) {
        this.identity = Objects.requireNonNull(identity);
        this.profile = Objects.requireNonNull(profile);
        this.contacts = Objects.requireNonNull(contacts);
        this.peers = Objects.requireNonNull(peers);
        this.sessions = Objects.requireNonNull(sessions);
        this.routing = Objects.requireNonNull(routing);
        this.mapper = Objects.requireNonNull(mapper);
        this.storage = Objects.requireNonNull(storage);
        this.changed = Objects.requireNonNull(changed);
    }

    public CompletionStage<Optional<ProfileDetails>> request(String peer, Supplier<CompletableFuture<Void>> prepare) {
        if (!valid(peer))
            throw new IllegalArgumentException("Invalid profile peer");
        if (blocked(peer))
            return CompletableFuture.completedFuture(Optional.empty());
        Pending item;
        synchronized (this) {
            if (closed)
                return CompletableFuture.failedFuture(new IllegalStateException("Profile exchange closed"));
            var existing = pending.get(peer);
            if (existing != null)
                return existing.future().minimalCompletionStage();
            long now = System.nanoTime();
            requested.entrySet().removeIf(e -> now - e.getValue() >= PEER_INTERVAL);
            if (pending.size() >= MAX_PENDING || requested.size() >= MAX_RECENT || requested.containsKey(peer))
                return CompletableFuture.failedFuture(new IllegalStateException("Profile request limit reached"));
            item = new Pending(UUID.randomUUID().toString(), now, new CompletableFuture<>());
            pending.put(peer, item);
            requested.put(peer, now);
        }
        try {
            prepare.get().whenComplete((unused, error) -> {
                if (error != null) {
                    fail(peer, item, error);
                    return;
                }
                try {
                    worker.execute(() -> {
                        try {
                            if (!active(peer, item))
                                return;
                            send(peer, item.id(), PacketType.PROFILE_QUERY, new byte[] { 1 }, null);
                        } catch (Exception e) {
                            fail(peer, item, e);
                        }
                    });
                } catch (RejectedExecutionException e) {
                    fail(peer, item, e);
                }
            });
        } catch (RuntimeException e) {
            fail(peer, item, e);
        }
        return item.future().minimalCompletionStage();
    }

    public synchronized Optional<ProfileDetails> cached(String peer) {
        return observe(peer).details();
    }

    public synchronized ProfileCache.Observation observe(String peer) {
        if (blocked(peer))
            cache.update(peer, Optional.empty());
        return cache.observe(peer);
    }

    public void receive(Packet packet) {
        if (closed || !identity.nodeId().equals(packet.destinationId()) || !valid(packet.sourceId())
                || !CanonicalUuid.isValid(packet.requestId())
                || (packet.type() != PacketType.PROFILE_QUERY && packet.type() != PacketType.PROFILE_RESULT))
            return;
        if (packet.type() == PacketType.PROFILE_RESULT && !hasPendingResponse(packet))
            return;
        try {
            worker.execute(() -> {
                try {
                    if (closed)
                        return;
                    if (packet.type() == PacketType.PROFILE_QUERY)
                        answer(packet);
                    else
                        accept(packet);
                } catch (Exception ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private synchronized boolean hasPendingResponse(Packet packet) {
        Pending item = pending.get(packet.sourceId());
        return item != null && item.id().equals(packet.requestId()) && active(packet.sourceId(), item);
    }

    private void answer(Packet packet) throws Exception {
        byte[] plain = open(packet);
        try {
            if (plain.length != 1 || plain[0] != 1 || !allowReply(packet.sourceId()))
                return;
            var local = profile.get();
            boolean contact = local.visibility() == ProfileDetails.Visibility.CONTACTS
                    && contacts.find(packet.sourceId()).isPresent();
            byte[] response = ProfileWire
                    .encode(blocked(packet.sourceId()) ? Optional.empty() : ProfileWire.permitted(local, contact));
            try {
                var path = new ArrayList<>(packet.path());
                Collections.reverse(path);
                send(packet.sourceId(), packet.requestId(), PacketType.PROFILE_RESULT, response, path);
            } finally {
                Arrays.fill(response, (byte) 0);
            }
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private void accept(Packet packet) throws Exception {
        Pending item;
        synchronized (this) {
            item = pending.get(packet.sourceId());
            if (item == null || !item.id().equals(packet.requestId()) || !active(packet.sourceId(), item))
                return;
        }
        byte[] plain = open(packet);
        Optional<ProfileDetails> result;
        try {
            result = ProfileWire.decode(plain);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
        boolean updated;
        synchronized (this) {
            if (!active(packet.sourceId(), item))
                return;
            if (blocked(packet.sourceId()))
                result = Optional.empty();
            pending.remove(packet.sourceId());
            updated = cache.update(packet.sourceId(), result);
        }
        persist(packet.sourceId(), result, updated);
        item.future().complete(result);
        if (updated)
            try {
                changed.run();
            } catch (RuntimeException ignored) {
            }
    }

    public void forgetBlocked(String peer) {
        if (!valid(peer))
            return;
        synchronized (this) {
            cache.update(peer, Optional.empty());
        }
        persist(peer, Optional.empty(), true);
    }

    private void persist(String peer, Optional<ProfileDetails> result, boolean updated) {
        synchronized (persistenceLock) {
            if (closed)
                return;
            try {
                if (blocked(peer) || result.isEmpty()) {
                    storage.remove(peer);
                    persisted.remove(peer);
                } else if (updated || !persisted.contains(peer)) {
                    storage.save(peer, result.orElseThrow());
                    persisted.remove(peer);
                    persisted.add(peer);
                    while (persisted.size() > 256)
                        persisted.removeFirst();
                }
            } catch (Exception error) {
                persisted.remove(peer);
                System.err.println("[sencentra] Remote profile cache could not be updated");
            }
        }
    }

    private void send(String peer, String id, PacketType type, byte[] plain, List<String> path) throws Exception {
        if (closed)
            throw new IOException("Profile exchange closed");
        String context = context(type, id);
        byte[] ciphertext;
        try (var keys = sessions.findSession(peer)
                .orElseThrow(() -> new GeneralSecurityException("No profile session"))) {
            ciphertext = encryption.encrypt(keys, context, identity.nodeId(), peer, plain);
        }
        byte[] signature = signatures.sign(identity.keyPair().getPrivate(), context, identity.nodeId(), peer,
                ciphertext);
        var packet = new Packet(type, identity.nodeId(), peer, id, 0, List.of(), 0,
                mapper.valueToTree(new ProfilePayload(ciphertext, signature)));
        if (path == null)
            routing.sendRoutedPacket(packet);
        else
            routing.sendAlongPath(packet, path);
    }

    private byte[] open(Packet packet) throws Exception {
        try (var keys = sessions.findSession(packet.sourceId())
                .orElseThrow(() -> new GeneralSecurityException("No profile session"))) {
            var payload = JsonDecoding.tree(mapper, packet.payload(), ProfilePayload.class);
            byte[] encoded = peers.findPeerById(packet.sourceId()).orElseThrow().publicKey();
            if (!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded))
                    .equals(packet.sourceId()))
                throw new GeneralSecurityException("Invalid profile identity");
            var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
            String context = context(packet.type(), packet.requestId());
            byte[] ciphertext = payload.ciphertext();
            if (!signatures.verify(key, context, packet.sourceId(), identity.nodeId(), ciphertext, payload.signature()))
                throw new GeneralSecurityException("Invalid profile signature");
            return encryption.decrypt(keys, context, packet.sourceId(), identity.nodeId(), ciphertext);
        }
    }

    private static String context(PacketType type, String id) {
        return (type == PacketType.PROFILE_QUERY ? "profile-query-v1:" : "profile-result-v1:") + id;
    }

    private synchronized boolean allowReply(String peer) {
        long now = System.nanoTime();
        recent.entrySet().removeIf(e -> now - e.getValue() >= PEER_INTERVAL);
        while (!replies.isEmpty() && now - replies.getFirst() >= REPLY_WINDOW)
            replies.removeFirst();
        if (closed || recent.containsKey(peer) || recent.size() >= MAX_RECENT || replies.size() >= MAX_REPLIES)
            return false;
        recent.put(peer, now);
        replies.addLast(now);
        return true;
    }

    private synchronized boolean active(String peer, Pending item) {
        return !closed && pending.get(peer) == item && System.nanoTime() - item.time() < REQUEST_TTL;
    }

    private boolean valid(String peer) {
        return peer != null && NodeIdentity.isCanonicalId(peer) && !identity.nodeId().equals(peer);
    }

    private void fail(String peer, Pending item, Throwable failure) {
        synchronized (this) {
            if (!pending.remove(peer, item))
                return;
        }
        item.future().completeExceptionally(failure);
    }

    public void expire() {
        var expired = new ArrayList<Pending>();
        synchronized (this) {
            long now = System.nanoTime();
            pending.entrySet().removeIf(e -> {
                if (now - e.getValue().time() < REQUEST_TTL)
                    return false;
                expired.add(e.getValue());
                return true;
            });
        }
        for (var item : expired)
            item.future().completeExceptionally(new TimeoutException("Profile request timed out"));
    }

    @Override
    public void close() {
        List<Pending> items;
        synchronized (this) {
            closed = true;
            items = List.copyOf(pending.values());
            pending.clear();
            cache.clear();
            recent.clear();
            requested.clear();
            replies.clear();
            worker.shutdownNow();
        }
        synchronized (persistenceLock) {
            persisted.clear();
        }
        for (var item : items)
            item.future().completeExceptionally(new CancellationException("Profile exchange closed"));
    }

    public boolean awaitTermination(long millis) throws InterruptedException {
        return worker.awaitTermination(millis, TimeUnit.MILLISECONDS);
    }
}
