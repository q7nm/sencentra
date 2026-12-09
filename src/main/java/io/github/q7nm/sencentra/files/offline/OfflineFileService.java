package io.github.q7nm.sencentra.files.offline;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import io.github.q7nm.sencentra.concurrent.ShutdownWait;
import io.github.q7nm.sencentra.files.messaging.FileMessages;
import io.github.q7nm.sencentra.files.storage.FileProgressStorage;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.transfer.LiveFileTransferService;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.network.relay.StorageCapacityService;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

public final class OfflineFileService implements AutoCloseable {

    private final String localId;
    private final PeerManager peers;
    private final FileSpool spool;
    private final FileProgressStorage progress;
    private final FileMessages.Completion messaging;
    private final LiveFileTransferService live;
    private final FileShardPlacementStorage placements;
    private final FileShardImportStorage imports;
    private final FileShardUploader uploader;
    private final FileShardImporter importer;
    private final FileShardReceiptCollector collector;
    private final StorageCapacityService capacity;
    private final Runnable changed;
    private final ScheduledExecutorService workers = Executors.newScheduledThreadPool(4,
            task -> ShutdownWait.newWorker(task, "sencentra-offline-file"));
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile boolean closed;
    private String outgoingCursor, incomingCursor, lastObjectPeer = "", lastReceiptPeer = "";
    private final FilePlacementRetry placementRetry = new FilePlacementRetry();
    private final FilePlacementRetry completionRetry = new FilePlacementRetry();
    private final Map<String, String> objectCursors = new HashMap<>();
    private final Map<String, String> receiptCursors = new HashMap<>();

    public OfflineFileService(NodeIdentity identity, PeerManager peers, DatabaseManager database, FileSpool spool,
            FileProgressStorage progress, FileMessages.Completion messaging, LiveFileTransferService live,
            StorageCapacityService capacity, Runnable changed) {
        localId = identity.nodeId();
        this.peers = Objects.requireNonNull(peers);
        this.spool = Objects.requireNonNull(spool);
        this.progress = Objects.requireNonNull(progress);
        this.messaging = Objects.requireNonNull(messaging);
        this.live = Objects.requireNonNull(live);
        this.capacity = Objects.requireNonNull(capacity);
        this.changed = Objects.requireNonNull(changed);
        placements = new FileShardPlacementStorage(database);
        imports = new FileShardImportStorage(database);
        uploader = new FileShardUploader(identity, peers, capacity, spool, placements);
        importer = new FileShardImporter(identity, spool, imports, capacity);
        collector = new FileShardReceiptCollector(localId, spool, placements, capacity.receipts());
    }

    public void setRelayAllowed(Predicate<String> policy) {
        uploader.setRelayAllowed(policy);
    }

    public synchronized void start() {
        if (closed)
            throw new IllegalStateException("Offline file service closed");
        if (started.compareAndSet(false, true)) {
            workers.scheduleWithFixedDelay(() -> run("upload", this::uploadNext), 2, 2, TimeUnit.SECONDS);
            workers.scheduleWithFixedDelay(() -> run("object polling", this::pollObjects), 2, 3, TimeUnit.SECONDS);
            workers.scheduleWithFixedDelay(() -> run("receipt polling", this::pollReceipts), 2, 3, TimeUnit.SECONDS);
            workers.scheduleWithFixedDelay(() -> run("completion", this::completeIncoming), 2, 2, TimeUnit.SECONDS);
        }
    }

    private void uploadNext() throws Exception {
        placements.cleanup(System.currentTimeMillis());
        if (peers.getConnectedPeerCount() == 0)
            return;
        placementRetry.cleanup(System.nanoTime());
        var ids = progress.offlineCandidates(localId, outgoingCursor, false);
        for (String id : ids) {
            if (stopping())
                return;
            outgoingCursor = id;
            if (!live.offlineAllowed(id) || !placementRetry.ready(id, System.nanoTime()))
                continue;
            try {
                var outcome = uploader.placeNext(id, () -> !stopping() && live.offlineAllowed(id));
                placementRetry.record(id, outcome, System.nanoTime());
                if (outcome == FileShardUploader.Outcome.STORED)
                    changed.run();
            } catch (InterruptedException exception) {
                throw exception;
            } catch (Exception exception) {
                placementRetry.record(id, FileShardUploader.Outcome.UNCERTAIN, System.nanoTime());
                throw exception;
            }
            return;
        }
        outgoingCursor = null;
    }

    private void pollReceipts() throws Exception {
        var connected = peers.getConnectedPeerIds().stream().sorted().toList();
        receiptCursors.keySet().retainAll(connected);
        if (connected.isEmpty())
            return;
        String relay = connected.stream().filter(id -> id.compareTo(lastReceiptPeer) > 0).findFirst()
                .orElse(connected.getFirst());
        lastReceiptPeer = relay;
        if (stopping())
            return;
        var page = collector.collect(relay, receiptCursors.get(relay));
        if (page.nextCursor() == null)
            receiptCursors.remove(relay);
        else
            receiptCursors.put(relay, page.nextCursor());
        if (page.changed() > 0)
            changed.run();
    }

    private void pollObjects() throws Exception {
        imports.cleanup(System.currentTimeMillis());
        var connected = peers.getConnectedPeerIds().stream().sorted().toList();
        objectCursors.keySet().retainAll(connected);
        if (connected.isEmpty())
            return;
        String relay = connected.stream().filter(id -> id.compareTo(lastObjectPeer) > 0).findFirst()
                .orElse(connected.getFirst());
        lastObjectPeer = relay;
        if (stopping())
            return;
        var objects = capacity.downloads().list(relay, objectCursors.get(relay)).get(12, TimeUnit.SECONDS);
        for (var object : objects) {
            if (stopping())
                return;
            objectCursors.put(relay, object.id());
            if (object.kind() != RelayStorage.Kind.FILE)
                continue;
            try {
                var outcome = importer.importObject(relay, object, changed);
                if (outcome != FileShardImporter.Outcome.DEFERRED)
                    changed.run();
            } catch (InterruptedException exception) {
                throw exception;
            } catch (Exception exception) {
                report("import", exception);
            }
            return;
        }
        if (objects.size() < RelayStorage.DOWNLOAD_PAGE_SIZE)
            objectCursors.remove(relay);
    }

    private void completeIncoming() throws Exception {
        completionRetry.cleanup(System.nanoTime());
        var ids = progress.offlineCandidates(localId, incomingCursor, true);
        for (String id : ids) {
            if (stopping())
                return;
            incomingCursor = id;
            if (!completionRetry.ready(id, System.nanoTime()))
                continue;
            try {
                var snapshot = spool.snapshot(id);
                if (snapshot.isEmpty() || snapshot.get().direction() != FileSpool.Direction.IN)
                    continue;
                var file = snapshot.get();
                if (file.receivedChunks() != file.manifest().chunkCount())
                    continue;
                if (!spool.complete(id))
                    continue;
                if (messaging.queueFileCompletion(id))
                    changed.run();
            } catch (InterruptedException stopped) {
                throw stopped;
            } catch (Exception exception) {
                completionRetry.record(id, FileShardUploader.Outcome.UNCERTAIN, System.nanoTime());
                report("completion", exception);
            }
            return;
        }
        incomingCursor = null;
    }

    private boolean stopping() {
        return closed || Thread.currentThread().isInterrupted();
    }

    private void run(String stage, Action action) {
        if (stopping())
            return;
        try {
            action.run();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (Exception exception) {
            report(stage, exception);
        }
    }

    private void report(String stage, Exception exception) {
        if (closed)
            return;
        var description = new StringBuilder(exception.getClass().getSimpleName());
        Throwable failure = exception;
        for (int depth = 0; depth < 8; depth++) {
            var cause = failure.getCause();
            if (cause == null || cause == failure)
                break;
            description.append(" -> ").append(cause.getClass().getSimpleName());
            failure = cause;
        }
        System.err.println("[sencentra] Offline file " + stage + " failed: " + description);
    }

    public synchronized void stop() {
        if (closed)
            return;
        closed = true;
        workers.shutdownNow();
    }

    @Override
    public void close() {
        ShutdownWait.requireExternalThread();
        stop();
        ShutdownWait.finish("offline file workers", ShutdownWait.executor(workers));
    }

    @FunctionalInterface
    private interface Action {

        void run() throws Exception;
    }
}
