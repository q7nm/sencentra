package io.github.q7nm.sencentra.app.offline;

import io.github.q7nm.sencentra.protocol.JsonDecoding;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.messaging.MessagingService;
import io.github.q7nm.sencentra.network.relay.RelayDownloadService;
import io.github.q7nm.sencentra.network.relay.RelayReceiptService;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.storage.offline.OfflineImportStorage;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class OfflineInboxService implements AutoCloseable {

    private static final int MAX_PEERS_PER_POLL = 2;
    private static final int MAX_OBJECTS_PER_PEER = 4;
    private static final int MAX_ENVELOPE_BYTES = 1024 * 1024;
    private static final long CLOCK_TOLERANCE = TimeUnit.MINUTES.toMillis(5);

    private final PeerManager peers;
    private final RelayDownloadService downloads;
    private final RelayReceiptService receipts;
    private final OfflineEncryptionService encryption;
    private final MessagingService messaging;
    private final OfflineImportStorage imports;
    private final ObjectMapper mapper;

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "sencentra-offline-inbox");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<String, String> cursors = new HashMap<>();
    private final Map<String, String> receiptCursors = new HashMap<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile boolean closed;
    private String lastPeerId = "";

    public OfflineInboxService(PeerManager peers, RelayDownloadService downloads,
            RelayReceiptService receipts, OfflineEncryptionService encryption, MessagingService messaging,
            OfflineImportStorage imports, ObjectMapper mapper) {
        this.peers = Objects.requireNonNull(peers);
        this.downloads = Objects.requireNonNull(downloads);
        this.receipts = Objects.requireNonNull(receipts);
        this.encryption = Objects.requireNonNull(encryption);
        this.messaging = Objects.requireNonNull(messaging);
        this.imports = Objects.requireNonNull(imports);
        this.mapper = Objects.requireNonNull(mapper);
    }

    public void start() {
        if (closed)
            throw new IllegalStateException("Offline inbox is closed");
        if (started.compareAndSet(false, true)) {
            worker.scheduleWithFixedDelay(this::poll, 2, 10, TimeUnit.SECONDS);
        }
    }

    private void poll() {
        if (closed)
            return;
        try {
            imports.cleanupExpired(System.currentTimeMillis());
            List<String> connected = peers.getConnectedPeerIds().stream().sorted().toList();
            cursors.keySet().retainAll(connected);
            receiptCursors.keySet().retainAll(connected);
            if (connected.isEmpty())
                return;
            int start = 0;
            while (start < connected.size() && connected.get(start).compareTo(lastPeerId) <= 0) {
                start++;
            }
            for (int i = 0; i < Math.min(MAX_PEERS_PER_POLL, connected.size()); i++) {
                if (closed || Thread.currentThread().isInterrupted())
                    return;
                String relayId = connected.get((start + i) % connected.size());
                lastPeerId = relayId;
                try {
                    try {
                        pollReceipts(relayId);
                    } catch (InterruptedException exception) {
                        throw exception;
                    } catch (Exception exception) {
                        System.err.println("[sencentra] Offline receipt poll failed: "
                                + exception.getClass().getSimpleName());
                    }
                    pollPeer(relayId);
                } catch (InterruptedException exception) {
                    throw exception;
                } catch (Exception exception) {
                    System.err.println("[sencentra] Offline inbox peer poll failed: "
                            + exception.getClass().getSimpleName());
                }
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (Exception exception) {
            System.err.println("[sencentra] Offline inbox failed: " + exception.getClass().getSimpleName());
        }
    }

    private void pollPeer(String relayId) throws Exception {
        var objects = downloads.list(relayId, cursors.get(relayId)).get(12, TimeUnit.SECONDS);
        int processed = 0;
        for (var object : objects) {
            if (closed || Thread.currentThread().isInterrupted())
                return;
            if (processed >= MAX_OBJECTS_PER_PEER)
                return;
            cursors.put(relayId, object.id());
            if (object.kind() != RelayStorage.Kind.MESSAGE)
                continue;
            processed++;
            try {
                var imported = imports.find(relayId, object.id(), System.currentTimeMillis());
                if (imported.isPresent()) {
                    if (!object.ownerId().equals(imported.get().sourceId())) {
                        throw new SecurityException("Imported reservation owner changed");
                    }
                    submitReceipt(relayId, object.id(), imported.get().messageId(), object.ownerId());
                } else {
                    importObject(relayId, object);
                }
            } catch (InterruptedException exception) {
                throw exception;
            } catch (Exception exception) {
                System.err.println("[sencentra] Offline object rejected or unavailable: "
                        + exception.getClass().getSimpleName());
            }
        }
        if (objects.size() < RelayStorage.DOWNLOAD_PAGE_SIZE)
            cursors.remove(relayId);
    }

    private void importObject(String relayId, RelayStorage.StoredObject object) throws Exception {
        long now = System.currentTimeMillis();
        if (object.bytes() > MAX_ENVELOPE_BYTES || object.expiresAt() <= now - CLOCK_TOLERANCE
                || object.expiresAt() > now + RelayStorage.MAX_RETENTION_MILLIS + CLOCK_TOLERANCE) {
            throw new IOException("Invalid offline object size or expiry");
        }

        int length = Math.toIntExact(object.bytes());
        int expectedChunks = (length + RelayStorage.MAX_CHUNK_BYTES - 1) / RelayStorage.MAX_CHUNK_BYTES;
        if (object.chunkCount() != expectedChunks) {
            throw new IOException("Invalid offline message chunk count");
        }

        byte[] data = new byte[length];
        int offset = 0;
        for (int i = 0; i < expectedChunks; i++) {
            if (closed || Thread.currentThread().isInterrupted())
                throw new InterruptedException();
            byte[] chunk = downloads.fetch(relayId, object.id(), i).get(12, TimeUnit.SECONDS)
                    .orElseThrow(() -> new IOException("Missing offline chunk"));
            int expected = Math.min(RelayStorage.MAX_CHUNK_BYTES, length - offset);
            if (chunk.length != expected)
                throw new IOException("Invalid offline chunk length");
            System.arraycopy(chunk, 0, data, offset, expected);
            offset += expected;
        }

        var envelope = JsonDecoding.read(mapper, data, OfflineEncryptionService.Envelope.class);
        if (!object.ownerId().equals(envelope.sourceId())) {
            throw new SecurityException("Offline sender does not match reservation owner");
        }
        if (closed || Thread.currentThread().isInterrupted())
            throw new InterruptedException();
        messaging.importOfflineMessage(envelope, encryption);
        imports.remember(relayId, object.id(), envelope.messageId(), envelope.sourceId(),
                object.expiresAt() + CLOCK_TOLERANCE);
        submitReceipt(relayId, object.id(), envelope.messageId(), envelope.sourceId());
    }

    private void submitReceipt(String relayId, String reservationId, String messageId, String sourceId)
            throws Exception {
        if (!receipts.submit(relayId, reservationId, messageId, sourceId).get(12, TimeUnit.SECONDS)) {
            throw new IOException("Relay did not accept delivery receipt");
        }
    }

    private void pollReceipts(String relayId) throws Exception {
        var page = receipts.list(relayId, receiptCursors.get(relayId)).get(12, TimeUnit.SECONDS);
        for (var receipt : page) {
            if (closed || Thread.currentThread().isInterrupted())
                throw new InterruptedException();
            receiptCursors.put(relayId, receipt.reservationId());
            try {
                messaging.acceptOfflineReceipt(receipt, relayId);
            } catch (Exception exception) {
                System.err.println("[sencentra] Offline receipt rejected: " + exception.getClass().getSimpleName());
            }
        }
        if (page.size() < RelayStorage.DOWNLOAD_PAGE_SIZE)
            receiptCursors.remove(relayId);
    }

    @Override
    public void close() {
        closed = true;
        worker.shutdownNow();
    }

    public boolean awaitTermination(long millis) throws InterruptedException {
        return worker.awaitTermination(millis, TimeUnit.MILLISECONDS);
    }
}
