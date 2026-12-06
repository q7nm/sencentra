package io.github.q7nm.sencentra.files.transfer;

import io.github.q7nm.sencentra.protocol.JsonDecoding;

import tools.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.concurrent.ShutdownWait;
import io.github.q7nm.sencentra.network.metrics.TokenBucket;
import java.util.LinkedHashMap;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.crypto.FileProof;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.transit.FileRouteRefusal;
import io.github.q7nm.sencentra.files.storage.FileProgressStorage;
import io.github.q7nm.sencentra.files.storage.FileProgressStorage.WindowChunkState;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.messaging.MessagingService;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.files.FileChunkPayload;
import io.github.q7nm.sencentra.protocol.payload.files.FileProofPayload;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.routing.FileRouteService;
import io.github.q7nm.sencentra.routing.Route;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Objects;
import java.util.UUID;

import jdk.jfr.Category;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LiveFileTransferService implements AutoCloseable {

    public record Snapshot(String transferId, long totalBytes, long confirmedBytes,
            boolean outgoing, boolean delivered, boolean localCopyAvailable, boolean paused) {
    }

    private record Search(FileProgressStorage.Progress row, long retryAt, CompletableFuture<List<Route>> future) {
    }

    private record RelayWindow(FileProgressStorage.Progress row, FileManifest manifest, Route route,
            long retryAt, List<byte[]> chunks, int index) {

        RelayWindow advance() {
            return new RelayWindow(row, manifest, route, retryAt, chunks, index + 1);
        }

        boolean exhausted() {
            return index - row.nextChunk() >= chunks.size();
        }
    }

    @Name("sencentra.FileRelayWindowSend")
    @Label("Relayed file window send")
    @Category({ "Sencentra", "Network" })
    @Enabled(false)
    @StackTrace(false)
    private static final class RelayWindowSendEvent extends Event {

        @Label("Registered pending attempts in window")
        int pendingAttempts;
        @Label("Effective wire rate (bytes/s)")
        long effectiveRate;
    }

    @Name("sencentra.FileRelayRateChange")
    @Label("Relayed file sender rate change")
    @Category({ "Sencentra", "Network" })
    @Enabled(false)
    @StackTrace(false)
    private static final class RelayRateChangeEvent extends Event {

        @Label("Reason")
        String reason;
        @Label("Effective wire rate (bytes/s)")
        long effectiveRate;
    }

    @Name("sencentra.FileRelayRefusal")
    @Label("Accepted file relay refusal")
    @Category({ "Sencentra", "Network" })
    @Enabled(false)
    @StackTrace(false)
    private static final class RelayRefusalEvent extends Event {

        @Label("Reason")
        String reason;
    }

    private static final int MAX_SEARCHES = 8;
    private long nextPoll;
    private long activeUntil;
    private static final long DIRECT_FRAME_ESTIMATE = 4L
            * ((FileManifest.CHUNK_BYTES + FileManifest.CHUNK_OVERHEAD + 2L) / 3) + 4096;

    private static final class DirectBudget {

        final TokenBucket bytes = new TokenBucket(NetworkLimits.DIRECT_FILE_BYTE_BURST,
                NetworkLimits.DIRECT_FILE_BYTES_PER_SECOND);
        final TokenBucket frames = new TokenBucket(NetworkLimits.DIRECT_FILE_FRAME_BURST,
                NetworkLimits.DIRECT_FILE_FRAMES_PER_SECOND);
        long touched;
    }

    private final Map<String, DirectBudget> directBudgets = new LinkedHashMap<>();
    private final RelaySendPacer relayPacer = new RelaySendPacer();
    private RelayWindow relayWindow;

    private final String localId;
    private final FileSpool spool;
    private final FileProgressStorage progress;
    private final MessagingService messaging;
    private final FileRouteService routes;
    private final DataRoutingService routing;
    private final ObjectMapper mapper;
    private final Runnable changed;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean wakePending = new AtomicBoolean();
    private volatile boolean closed;
    private final FileRoutePlanner planner = new FileRoutePlanner();
    private final Map<String, Search> searches = new HashMap<>();
    private final ConcurrentHashMap<String, Long> offlineUntil = new ConcurrentHashMap<>();
    private final FileAttemptTracker attempts = new FileAttemptTracker();
    private final ScheduledExecutorService sender = Executors.newSingleThreadScheduledExecutor(
            task -> ShutdownWait.newWorker(task, "sencentra-file-send"));
    private final ThreadPoolExecutor receiver = new ThreadPoolExecutor(1, 1, 0,
            TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(16),
            task -> ShutdownWait.newWorker(task, "sencentra-file-receive"));

    public LiveFileTransferService(String localId, FileSpool spool, FileProgressStorage progress,
            MessagingService messaging, FileRouteService routes, DataRoutingService routing,
            ObjectMapper mapper, Runnable changed) {
        this.localId = Objects.requireNonNull(localId);
        this.spool = Objects.requireNonNull(spool);
        this.progress = Objects.requireNonNull(progress);
        this.messaging = Objects.requireNonNull(messaging);
        this.routes = Objects.requireNonNull(routes);
        this.routing = Objects.requireNonNull(routing);
        this.mapper = Objects.requireNonNull(mapper);
        this.changed = Objects.requireNonNull(changed);
    }

    public long getRelaySendBytesPerSecond() {
        return relayPacer.getBytesPerSecond();
    }

    public void setRelaySendBytesPerSecond(long bytesPerSecond) {
        relayPacer.setBytesPerSecond(bytesPerSecond);
    }

    public static boolean handles(PacketType type) {
        return type == PacketType.FILE_CHUNK || type == PacketType.FILE_FINISH || type == PacketType.FILE_ACK
                || type == PacketType.FILE_REJECT;
    }

    public void start() {
        if (closed)
            throw new IllegalStateException("File transfer closed");
        if (started.compareAndSet(false, true))
            sender.scheduleWithFixedDelay(this::sendNext, 0, 25, TimeUnit.MILLISECONDS);
    }

    private void wakeSender() {
        if (closed || !started.get() || !wakePending.compareAndSet(false, true))
            return;
        try {
            sender.execute(() -> {
                wakePending.set(false);
                if (closed)
                    return;
                nextPoll = 0;
                sendNext();
            });
        } catch (RejectedExecutionException ignored) {
            wakePending.set(false);
        }
    }

    public boolean offlineAllowed(String transferId) {
        Long until = offlineUntil.get(transferId);
        return !closed && until != null && until - System.nanoTime() > 0;
    }

    private void allowOffline(String transferId) {
        long now = System.nanoTime();
        if (offlineUntil.size() >= 1024)
            offlineUntil.entrySet().removeIf(entry -> entry.getValue() - now <= 0);
        if (offlineUntil.size() < 1024 || offlineUntil.containsKey(transferId))
            offlineUntil.put(transferId, now + TimeUnit.SECONDS.toNanos(60));
    }

    private boolean admitDirectWindow(String peer, int frames) {
        long now = System.nanoTime();
        DirectBudget budget = directBudgets.get(peer);
        if (budget == null) {
            if (directBudgets.size() >= 1024) {
                directBudgets.values().removeIf(value -> now - value.touched >= TimeUnit.MINUTES.toNanos(5));
                if (directBudgets.size() >= 1024)
                    return false;
            }
            budget = new DirectBudget();
            directBudgets.put(peer, budget);
        }
        budget.touched = now;
        return budget.frames.tryConsume(frames) && budget.bytes.tryConsume(DIRECT_FRAME_ESTIMATE * frames);
    }

    private void sendNext() {
        if (closed || relayWindow != null)
            return;
        long tick = System.nanoTime();
        if (nextPoll != 0 && tick - nextPoll < 0)
            return;
        try {
            finishSearches();
            long now = System.currentTimeMillis();
            var candidate = progress.nextOutgoing(localId, now);
            if (candidate.isEmpty()) {
                nextPoll = tick + TimeUnit.MILLISECONDS.toNanos(
                        activeUntil != 0 && tick - activeUntil < 0 ? 25 : 250);
                return;
            }
            activeUntil = tick + TimeUnit.SECONDS.toNanos(2);
            nextPoll = 0;
            var row = candidate.get();
            if (searches.containsKey(row.transferId()))
                return;
            long retryAt = now + 30_000;
            if (!progress.reserveAttempt(row, now, retryAt))
                return;
            var previous = attempts.takeDue(row.transferId(), row.nextChunk(), now);
            attempts.discardTransfer(row.transferId());
            if (previous != null) {
                planner.failed(row.transferId(), previous.attempt().path());
                allowOffline(row.transferId());
            }

            var available = spool.outgoingManifest(row.transferId());
            if (available.isEmpty())
                return;
            FileManifest manifest = available.get();
            if (!manifest.sourceId().equals(localId) || !manifest.destinationId().equals(row.destinationId()))
                return;

            Route route = planner.select(row.transferId());
            if (route == null) {
                beginSearch(row, manifest, retryAt);
                return;
            }
            offlineUntil.remove(row.transferId());
            if (closed || !progress.find(row.transferId()).filter(row::equals).isPresent())
                return;
            if (route.path().size() == 2 && !admitDirectWindow(row.destinationId(),
                    Math.max(1, FileProgressStorage.directWindowEnd(row.nextChunk(), manifest.chunkCount())
                            - row.nextChunk()))) {
                progress.retryRejected(row, retryAt, System.currentTimeMillis() + 50);
                return;
            }
            if (route.path().size() > 2 && row.nextChunk() < manifest.chunkCount()) {
                int end = FileProgressStorage.directWindowEnd(row.nextChunk(), manifest.chunkCount());
                var chunks = spool.readCiphertextBatch(row.transferId(), row.nextChunk(), end - row.nextChunk());
                relayWindow = new RelayWindow(row, manifest, route, retryAt, chunks, row.nextChunk());
                sendRelayWindow();
                return;
            }
            if (route.path().size() > 2) {
                long delay = relayPacer.delayMillis(4096);
                if (delay > 0) {
                    progress.retryRejected(row, retryAt, System.currentTimeMillis() + delay);
                    return;
                }
            }
            if (row.nextChunk() < manifest.chunkCount()) {
                int end = FileProgressStorage.directWindowEnd(row.nextChunk(), manifest.chunkCount());
                var chunks = spool.readCiphertextBatch(row.transferId(), row.nextChunk(), end - row.nextChunk());
                for (int index = row.nextChunk(); index < end; index++) {
                    var current = progress.find(row.transferId()).orElse(null);
                    if (closed || current == null || current.delivered() || current.paused())
                        break;
                    if (index < current.nextChunk())
                        continue;
                    var chunk = new FileChunkPayload(row.transferId(), manifest.size(), index,
                            chunks.get(index - row.nextChunk()));
                    Packet packet = packet(PacketType.FILE_CHUNK, row.destinationId(), chunk);
                    if (index == row.nextChunk())
                        sendAttempt(packet, route, row, retryAt);
                    else
                        routing.sendAlongPath(packet, route.path());
                }
            } else if (row.nextChunk() == manifest.chunkCount()) {
                byte[] key = spool.copyFileKey(row.transferId());
                try {
                    var proof = new FileProofPayload(row.transferId(), manifest.size(), -1,
                            FileProof.create(manifest, key, false, -1));
                    sendAttempt(packet(PacketType.FILE_FINISH, row.destinationId(), proof), route, row, retryAt);
                } finally {
                    Arrays.fill(key, (byte) 0);
                }
            }
        } catch (Exception exception) {
            if (exception instanceof InterruptedException)
                Thread.currentThread().interrupt();
        }
    }

    private void sendRelayWindow() {
        RelayWindow window = relayWindow;
        if (closed || window == null) {
            relayWindow = null;
            return;
        }
        try {
            if (window.exhausted()) {
                relayWindow = null;
                return;
            }
            var row = window.row();
            int index = window.index();
            var state = progress.windowChunkState(row, window.retryAt(), index);
            if (state == WindowChunkState.INACTIVE) {
                relayWindow = null;
                return;
            }
            if (state == WindowChunkState.PENDING) {
                long delay = relayPacer.delayMillis(DIRECT_FRAME_ESTIMATE);
                if (delay > 0) {
                    sender.schedule(this::sendRelayWindow, delay, TimeUnit.MILLISECONDS);
                    return;
                }
                var chunk = new FileChunkPayload(row.transferId(), window.manifest().size(), index,
                        window.chunks().get(index - row.nextChunk()));
                Packet packet = packet(PacketType.FILE_CHUNK, row.destinationId(), chunk);
                var attempt = attempts.register(FileRouteRefusal.Attempt.from(packet, window.route().path()),
                        index, window.retryAt());
                if (attempt == null) {
                    relayWindow = null;
                    retryRelayWindow(window);
                    return;
                }
                var event = new RelayWindowSendEvent();
                if (event.isEnabled()) {
                    event.pendingAttempts = attempts.pendingInWindow(row.transferId(), window.retryAt());
                    event.effectiveRate = relayPacer.getEffectiveRate();
                }
                try {
                    routing.sendAlongPath(packet, window.route().path());
                    event.commit();
                } catch (Exception exception) {
                    attempts.discard(attempt);
                    planner.failed(row.transferId(), window.route().path());
                    if (planner.select(row.transferId()) == null)
                        allowOffline(row.transferId());
                    throw exception;
                }
            }
            RelayWindow next = window.advance();
            relayWindow = next.exhausted() ? null : next;
            if (relayWindow != null)
                sender.execute(this::sendRelayWindow);
        } catch (Exception exception) {
            relayWindow = null;
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return;
            }
            if (!closed) {
                try {
                    retryRelayWindow(window);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void retryRelayWindow(RelayWindow window) throws Exception {
        var current = progress.find(window.row().transferId()).orElse(null);
        if (current != null && !current.delivered() && !current.paused()
                && current.nextChunk() / FileProgressStorage.DIRECT_WINDOW == window.row().nextChunk()
                        / FileProgressStorage.DIRECT_WINDOW)
            progress.retryRejected(current, window.retryAt(), System.currentTimeMillis() + 2_000);
    }

    private void beginSearch(FileProgressStorage.Progress row, FileManifest manifest, long retryAt) throws Exception {
        var excluded = planner.exclusions(row.transferId());
        if (excluded == null || searches.size() >= MAX_SEARCHES) {
            progress.retryRejected(row, retryAt, System.currentTimeMillis() + 2_000);
            return;
        }
        try {
            var future = routes.findRoutes(row.destinationId(), Math.max(1, manifest.size()),
                    excluded.nodes(), excluded.paths(), excluded.retryablePaths()).orTimeout(25, TimeUnit.SECONDS);
            searches.put(row.transferId(), new Search(row, retryAt, future));
        } catch (RuntimeException exception) {
            allowOffline(row.transferId());
            progress.retryRejected(row, retryAt, System.currentTimeMillis() + 5_000);
        }
    }

    private void finishSearches() throws Exception {
        var iterator = searches.entrySet().iterator();
        while (iterator.hasNext()) {
            var search = iterator.next().getValue();
            if (!search.future().isDone())
                continue;
            iterator.remove();
            var row = search.row();
            long now = System.currentTimeMillis();
            List<Route> found;
            try {
                found = search.future().join();
            } catch (RuntimeException exception) {
                allowOffline(row.transferId());
                progress.retryRejected(row, search.retryAt(), now + 5_000);
                continue;
            }
            planner.update(row.transferId(), found);
            boolean usable = planner.select(row.transferId()) != null;
            if (usable)
                offlineUntil.remove(row.transferId());
            else
                allowOffline(row.transferId());
            progress.retryRejected(row, search.retryAt(), usable ? now : now + 5_000);
        }
    }

    private void sendAttempt(Packet packet, Route route, FileProgressStorage.Progress row, long retryAt)
            throws Exception {
        var attempt = attempts.register(FileRouteRefusal.Attempt.from(packet, route.path()), row.nextChunk(), retryAt);
        if (attempt == null)
            return;
        try {
            routing.sendAlongPath(packet, route.path());
        } catch (Exception exception) {
            attempts.discard(attempt);
            planner.failed(row.transferId(), route.path());
            if (planner.select(row.transferId()) == null)
                allowOffline(row.transferId());
            progress.retryRejected(row, retryAt, System.currentTimeMillis() + 2_000);
            throw exception;
        }
    }

    public void receive(Packet packet) {
        if (closed || !handles(packet.type()) || !localId.equals(packet.destinationId()))
            return;
        try {
            receiver.execute(new ReceiveTask(packet));
        } catch (RejectedExecutionException ignored) {
        }
    }

    private final class ReceiveTask implements Runnable {

        private final Packet packet;

        ReceiveTask(Packet packet) {
            this.packet = packet;
        }

        private boolean directChunk() {
            return packet.type() == PacketType.FILE_CHUNK && packet.path().size() == 2;
        }

        private boolean sameBatch(ReceiveTask other) {
            return other.directChunk() && packet.sourceId().equals(other.packet.sourceId())
                    && packet.payload().path("transferId").equals(other.packet.payload().path("transferId"));
        }

        @Override
        public void run() {
            if (closed)
                return;
            try {
                if (directChunk()) {
                    if (receiver.getQueue().isEmpty())
                        Thread.sleep(3);
                    var batch = new ArrayList<Packet>();
                    batch.add(packet);
                    while (batch.size() < FileProgressStorage.DIRECT_WINDOW) {
                        Runnable next = receiver.getQueue().peek();
                        if (!(next instanceof ReceiveTask task) || !sameBatch(task)
                                || !receiver.getQueue().remove(task))
                            break;
                        batch.add(task.packet);
                    }
                    receiveDirectBatch(batch);
                } else {
                    switch (packet.type()) {
                        case FILE_CHUNK -> receiveChunk(packet);
                        case FILE_FINISH -> receiveFinish(packet);
                        case FILE_ACK -> receiveAck(packet);
                        case FILE_REJECT -> receiveRefusal(packet);
                        default -> {
                        }
                    }
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (Exception exception) {
                if (!closed)
                    System.err.println("[sencentra] File packet rejected: " + exception.getClass().getSimpleName());
            }
        }
    }

    private void receiveDirectBatch(List<Packet> packets) throws Exception {
        var first = JsonDecoding.tree(mapper, packets.getFirst().payload(), FileChunkPayload.class);
        var chunks = new ArrayList<FileSpool.IncomingChunk>(packets.size());
        for (Packet packet : packets) {
            var chunk = JsonDecoding.tree(mapper, packet.payload(), FileChunkPayload.class);
            if (!first.transferId().equals(chunk.transferId()) || first.fileBytes() != chunk.fileBytes())
                throw new SecurityException("Inconsistent direct file batch");
            chunks.add(new FileSpool.IncomingChunk(chunk.index(), chunk.ciphertext()));
        }
        var result = spool.appendDirectBatch(first.transferId(), packets.getFirst().sourceId(), first.fileBytes(),
                chunks);
        if (result.inserted() > 0)
            changed.run();
        if (result.proofs().isEmpty())
            return;
        for (int i = 0; i < packets.size(); i++) {
            Packet original = packets.get(i);
            var proof = new FileProofPayload(first.transferId(), first.fileBytes(), chunks.get(i).index(),
                    result.proofs().get(i));
            routing.sendAlongPath(packet(PacketType.FILE_ACK, original.sourceId(), proof),
                    List.of(localId, original.sourceId()));
        }
    }

    private FileProgressStorage.Progress authorize(Packet packet, String id, boolean acknowledgement)
            throws Exception {
        var row = progress.find(id).orElseThrow(() -> new SecurityException("File not accepted"));
        if (acknowledgement
                ? !localId.equals(row.sourceId()) || !packet.sourceId().equals(row.destinationId())
                : !localId.equals(row.destinationId()) || !packet.sourceId().equals(row.sourceId())) {
            throw new SecurityException("Invalid file packet participants");
        }
        return row;
    }

    private static void recordRelayRateChange(String reason, long rate) {
        if (rate == 0)
            return;
        var event = new RelayRateChangeEvent();
        if (event.isEnabled()) {
            event.reason = reason;
            event.effectiveRate = rate;
            event.commit();
        }
    }

    private void receiveRefusal(Packet packet) throws Exception {
        var accepted = attempts.accept(packet, mapper);
        if (accepted == null)
            return;
        var pending = accepted.pending();
        var attempt = pending.attempt();
        var row = progress.find(attempt.transferId()).orElse(null);
        if (row == null || row.delivered() || !localId.equals(row.sourceId())
                || row.paused() || !attempt.path().getLast().equals(row.destinationId()))
            return;
        if (attempt.type() == PacketType.FILE_CHUNK && attempt.path().size() > 2) {
            if (progress.windowChunkState(row, pending.retryAt(), attempt.index()) != WindowChunkState.PENDING)
                return;
        } else if (row.nextChunk() != pending.nextChunk()) {
            return;
        }
        long delay = accepted.reason() == FileRouteRefusal.Reason.RATE ? 1_000 : 2_000;
        if (progress.retryRejected(row, pending.retryAt(), System.currentTimeMillis() + delay)) {
            if (accepted.reason() == FileRouteRefusal.Reason.RATE)
                recordRelayRateChange("RATE", relayPacer.rateRefused());
            planner.refused(row.transferId(), accepted.relayId(), accepted.reason(), attempt.path());
            var event = new RelayRefusalEvent();
            if (event.isEnabled()) {
                event.reason = accepted.reason().name();
                event.commit();
            }
            if (planner.select(row.transferId()) == null)
                allowOffline(row.transferId());
            changed.run();
        }
    }

    private void receiveChunk(Packet packet) throws Exception {
        var chunk = JsonDecoding.tree(mapper, packet.payload(), FileChunkPayload.class);
        var row = authorize(packet, chunk.transferId(), false);
        if (row.paused() && !row.delivered())
            return;
        FileManifest manifest = spool.incomingManifest(row.transferId()).orElseThrow();
        if (chunk.fileBytes() != manifest.size())
            throw new SecurityException("File size mismatch");
        if (spool.appendIncoming(row.transferId(), chunk.index(), chunk.ciphertext()))
            changed.run();
        byte[] key = spool.copyFileKey(row.transferId());
        try {
            acknowledge(packet, manifest, key, chunk.index());
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private void receiveFinish(Packet packet) throws Exception {
        var finish = JsonDecoding.tree(mapper, packet.payload(), FileProofPayload.class);
        var row = authorize(packet, finish.transferId(), false);
        if (row.paused() && !row.delivered())
            return;
        if (finish.index() != -1)
            throw new SecurityException("Invalid finish proof");
        try (var offer = messaging.readFileOffer(row.transferId())) {
            FileManifest manifest = offer.manifest();
            byte[] key = offer.copyKey();
            try {
                if (finish.fileBytes() != manifest.size()
                        || !FileProof.verify(manifest, key, false, -1, finish.proof())) {
                    throw new SecurityException("Invalid finish proof");
                }
                if (!row.delivered()) {
                    spool.complete(row.transferId());
                    messaging.queueFileCompletion(row.transferId());
                    if (!progress.find(row.transferId())
                            .filter(nonnullValue -> java.util.Objects.requireNonNull(nonnullValue).delivered())
                            .isPresent())
                        return;
                }
                acknowledge(packet, manifest, key, -1);
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        }
    }

    private void receiveAck(Packet packet) throws Exception {
        var ack = JsonDecoding.tree(mapper, packet.payload(), FileProofPayload.class);
        var row = authorize(packet, ack.transferId(), true);
        if (row.delivered())
            return;
        FileManifest manifest = spool.outgoingManifest(row.transferId()).orElseThrow();
        byte[] key = spool.copyFileKey(row.transferId());
        try {
            if (ack.fileBytes() != manifest.size()
                    || !FileProof.verify(manifest, key, true, ack.index(), ack.proof())) {
                throw new SecurityException("Invalid file acknowledgement");
            }
            boolean accepted = packet.path().size() == 2
                    ? progress.acknowledgeDirect(row.transferId(), localId, packet.sourceId(), ack.index(),
                            manifest.chunkCount())
                    : progress.acknowledgeRelayed(row.transferId(), localId, packet.sourceId(), ack.index(),
                            manifest.chunkCount());
            if (accepted) {
                offlineUntil.remove(row.transferId());
                attempts.acknowledged(row.transferId(), ack.index() == -1 ? row.nextChunk() : ack.index());
                if (packet.path().size() > 2 && ack.index() >= 0)
                    recordRelayRateChange("ACK", relayPacer.acknowledged());
                if (ack.index() == -1) {
                    attempts.discardTransfer(row.transferId());
                    planner.complete(row.transferId());
                }
                wakeSender();
                changed.run();
            }
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private void acknowledge(Packet original, FileManifest manifest, byte[] key, int index) throws Exception {
        var proof = new FileProofPayload(manifest.transferId(), manifest.size(), index,
                FileProof.create(manifest, key, true, index));
        var reverse = new ArrayList<>(original.path());
        Collections.reverse(reverse);
        routing.sendAlongPath(packet(PacketType.FILE_ACK, original.sourceId(), proof), reverse);
    }

    private Packet packet(PacketType type, String destination, Object payload) {
        return new Packet(type, localId, destination, UUID.randomUUID().toString(), 0, List.of(), 0,
                mapper.valueToTree(payload));
    }

    public Snapshot snapshot(String transferId) throws Exception {
        var row = progress.find(transferId).orElseThrow(() -> new IllegalArgumentException("File not accepted"));
        if (!localId.equals(row.sourceId()) && !localId.equals(row.destinationId()))
            throw new SecurityException("Foreign file");
        var manifest = messaging.readFileManifest(transferId);
        long total = manifest.size();
        var local = spool.snapshot(transferId);
        boolean outgoing = localId.equals(row.sourceId());
        long confirmed = outgoing ? progress.confirmedBytes(manifest)
                : row.delivered() ? total
                        : local.map(nonnullValue -> java.util.Objects.requireNonNull(nonnullValue)
                                .confirmedPlaintextBytes()).orElse(0L);
        return new Snapshot(transferId, total, confirmed, outgoing, row.delivered(), local.isPresent(), row.paused());
    }

    public void export(String transferId, Path path) throws Exception {
        export(transferId, path, FileWorkProgress.NONE);
    }

    public void export(String transferId, Path path, FileWorkProgress work) throws Exception {
        if (closed)
            throw new IllegalStateException("File transfer closed");
        var row = progress.find(transferId).orElseThrow(() -> new IllegalArgumentException("File not accepted"));
        if (!localId.equals(row.destinationId()) || !row.delivered())
            throw new IllegalStateException("File not received");
        spool.export(transferId, path, work);
        changed.run();
    }

    @Override
    public void close() {
        ShutdownWait.requireExternalThread();
        closed = true;
        sender.shutdownNow();
        receiver.shutdownNow();
        ShutdownWait.finish("live file workers", ShutdownWait.executor(sender), ShutdownWait.executor(receiver));
    }
}
