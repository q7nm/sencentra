package io.github.q7nm.sencentra.app.offline;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.network.relay.RelayUploadService;
import io.github.q7nm.sencentra.network.relay.StorageCapacityService;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.payload.storage.StorageCapacityPayload;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.storage.offline.OfflineKeyStorage;
import io.github.q7nm.sencentra.storage.offline.OfflinePlacementStorage;
import io.github.q7nm.sencentra.storage.offline.OfflinePlacementStorage.Placement;
import io.github.q7nm.sencentra.storage.offline.OfflinePlacementStorage.State;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.stream.Collectors;

public final class OfflineDeliveryService {

    private static final long DEFAULT_RETENTION_MILLIS = TimeUnit.HOURS.toMillis(24);
    private static final long EXPIRY_MARGIN_MILLIS = TimeUnit.MINUTES.toMillis(1);
    private static final int MAX_CAPACITY_QUERIES = 8;
    private static final int MAX_RELAY_ATTEMPTS = 3;

    private record Candidate(String peerId, StorageCapacityPayload capacity) {
    }

    private final String localId;
    private final PeerManager peers;
    private final StorageCapacityService capacity;
    private final RelayUploadService uploads;
    private final OfflineEncryptionService encryption;
    private final OfflineKeyStorage keys;
    private final HistoryEncryptionService history;
    private final OfflinePlacementStorage placements;
    private final ObjectMapper mapper;
    private volatile Predicate<String> relayAllowed = id -> true;

    public void setRelayAllowed(Predicate<String> policy) {
        relayAllowed = Objects.requireNonNull(policy);
    }

    public OfflineDeliveryService(String localId, PeerManager peers, StorageCapacityService capacity,
            OfflineEncryptionService encryption, OfflineKeyStorage keys,
            HistoryEncryptionService history, OfflinePlacementStorage placements, ObjectMapper mapper) {
        this.localId = Objects.requireNonNull(localId);
        this.peers = Objects.requireNonNull(peers);
        this.capacity = Objects.requireNonNull(capacity);
        this.uploads = capacity.uploads();
        this.encryption = Objects.requireNonNull(encryption);
        this.keys = Objects.requireNonNull(keys);
        this.history = Objects.requireNonNull(history);
        this.placements = Objects.requireNonNull(placements);
        this.mapper = Objects.requireNonNull(mapper);
    }

    @FunctionalInterface
    public interface Admission {
        boolean allowed() throws Exception;
    }

    public Optional<Placement> place(Message message) throws Exception {
        return place(message, () -> true);
    }

    // The database atomically claims each message; no network wait needs a global
    // monitor.
    public Optional<Placement> place(Message message, Admission admission) throws Exception {
        Objects.requireNonNull(message);
        Objects.requireNonNull(admission);
        if (!admission.allowed())
            return Optional.empty();
        if (!localId.equals(message.sourceId())
                || !("QUEUED".equals(message.status()) || "SENT".equals(message.status()))) {
            throw new IllegalArgumentException("Only local pending messages can be placed");
        }

        var active = placements.findActive(message.messageId(), System.currentTimeMillis());
        if (active.isPresent())
            return active;

        var recipient = keys.find(message.destinationId());
        if (recipient.isEmpty())
            return Optional.empty();

        byte[] localPayload = message.localPayload();
        byte[] plaintext = null;
        byte[] serialized;
        try {
            plaintext = history.decrypt(localPayload, message.messageId(), localId, message.destinationId());
            if (!message.control())
                MessageContent.normalizeStoredForward(plaintext);
            var envelope = encryption.encrypt(message.messageId(), message.destinationId(),
                    message.createdAt(), plaintext, recipient.get());
            serialized = mapper.writeValueAsBytes(envelope);
        } finally {
            if (plaintext != null)
                Arrays.fill(plaintext, (byte) 0);
            if (localPayload != null)
                Arrays.fill(localPayload, (byte) 0);
        }

        List<Candidate> candidates = findCandidates(message.destinationId(), serialized.length);
        int attempts = 0;
        for (Candidate candidate : candidates) {
            if (!admission.allowed())
                return Optional.empty();
            if (!relayAllowed.test(candidate.peerId()))
                continue;
            if (attempts++ >= MAX_RELAY_ATTEMPTS)
                break;
            long retention = Math.min(DEFAULT_RETENTION_MILLIS, candidate.capacity().maxRetentionMillis());
            long now = System.currentTimeMillis();
            String reservationId = UUID.randomUUID().toString();
            long uploadRetry = now + Math.min(retention, RelayStorage.UPLOAD_WINDOW_MILLIS)
                    + EXPIRY_MARGIN_MILLIS;
            if (!placements.begin(message.messageId(), localId, message.destinationId(),
                    candidate.peerId(), reservationId, now, uploadRetry)) {
                return placements.findActive(message.messageId(), System.currentTimeMillis());
            }

            try {
                var reserved = await(uploads.reserve(candidate.peerId(), message.destinationId(),
                        RelayStorage.Kind.MESSAGE, serialized.length, retention, reservationId));
                if (!reserved.accepted()) {
                    placements.clear(message.messageId(), reservationId);
                    continue;
                }

                int index = 0;
                for (int offset = 0; offset < serialized.length; offset += RelayStorage.MAX_CHUNK_BYTES) {
                    if (!admission.allowed() || !relayAllowed.test(candidate.peerId()))
                        throw new IOException("Offline placement no longer permitted");
                    int end = Math.min(serialized.length, offset + RelayStorage.MAX_CHUNK_BYTES);
                    byte[] chunk = Arrays.copyOfRange(serialized, offset, end);
                    if (!await(uploads.append(candidate.peerId(), reservationId, index++, chunk)).accepted()) {
                        throw new IOException("Relay rejected an upload chunk");
                    }
                }
            } catch (ExecutionException | TimeoutException | IOException failure) {
                if (cancel(message.messageId(), candidate.peerId(), reservationId))
                    continue;
                return placements.findActive(message.messageId(), System.currentTimeMillis());
            }

            if (!admission.allowed() || !relayAllowed.test(candidate.peerId())) {
                cancel(message.messageId(), candidate.peerId(), reservationId);
                return Optional.empty();
            }
            long storedRetry = System.currentTimeMillis() + retention + EXPIRY_MARGIN_MILLIS;
            if (!placements.transition(message.messageId(), reservationId, State.UPLOADING,
                    State.COMMITTING, storedRetry)) {
                throw new IOException("Local relay placement changed before commit");
            }

            try {
                if (!await(uploads.commit(candidate.peerId(), reservationId)).accepted()) {
                    if (cancel(message.messageId(), candidate.peerId(), reservationId))
                        continue;
                    return placements.findActive(message.messageId(), System.currentTimeMillis());
                }
            } catch (ExecutionException | TimeoutException failure) {
                return placements.findActive(message.messageId(), System.currentTimeMillis());
            }

            if (!placements.transition(message.messageId(), reservationId, State.COMMITTING,
                    State.STORED, storedRetry)) {
                throw new IOException("Local relay placement changed after commit");
            }
            return placements.findActive(message.messageId(), System.currentTimeMillis());
        }
        return Optional.empty();
    }

    public Optional<Placement> findActivePlacement(String messageId) throws SQLException {
        return placements.findActive(messageId, System.currentTimeMillis());
    }

    private List<Candidate> findCandidates(String destinationId, int bytes) throws InterruptedException {
        var ids = new ArrayList<>(peers.getConnectedPeerIds());
        ids.removeIf(id -> id.equals(localId) || id.equals(destinationId) || !relayAllowed.test(id));
        Collections.shuffle(ids);

        List<CompletableFuture<Candidate>> queries = ids.stream().limit(MAX_CAPACITY_QUERIES)
                .map(id -> capacity.query(id)
                        .handle((value, error) -> error == null && value != null && value.availableBytes() >= bytes
                                && value.availableSlots() > 0 && value.maxRetentionMillis() >= 60_000
                                        ? new Candidate(id, value)
                                        : null))
                .toList();

        try {
            CompletableFuture.allOf(queries.toArray(CompletableFuture[]::new)).get(6, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException ignored) {
        }

        return queries.stream().filter(nonnullValue -> Objects.requireNonNull(nonnullValue).isDone())
                .filter(future -> !future.isCompletedExceptionally() && !future.isCancelled())
                .<Candidate>map(future -> future.getNow(null)).filter(Objects::nonNull)
                .sorted(Comparator.comparingLong((Candidate c) -> c.capacity().availableBytes()).reversed())
                .collect(Collectors.<Candidate>toUnmodifiableList());
    }

    private boolean cancel(String messageId, String relayId, String reservationId) throws Exception {
        try {
            if (!await(uploads.cancel(relayId, reservationId)).accepted())
                return false;
            placements.clear(messageId, reservationId);
            return true;
        } catch (ExecutionException | TimeoutException failure) {
            return false;
        }
    }

    private static RelayUploadService.Result await(CompletableFuture<RelayUploadService.Result> future)
            throws InterruptedException, ExecutionException, TimeoutException {
        return future.get(12, TimeUnit.SECONDS);
    }
}
