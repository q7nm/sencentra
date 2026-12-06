package io.github.q7nm.sencentra.files.offline;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.storage.FileProgressStorage;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.network.relay.RelayUploadService;
import io.github.q7nm.sencentra.network.relay.StorageCapacityService;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;

public final class FileShardUploader {

    private static final long REQUEST_MARGIN = 35_000;
    private static final long CLOCK_TOLERANCE = 5_000;

    public enum Outcome {

        STORED, NO_PLAN, DEFERRED, REFUSED, UNCERTAIN
    }

    private final NodeIdentity identity;
    private final PeerManager peers;
    private final StorageCapacityService capacity;
    private final RelayUploadService uploads;
    private final FileSpool spool;
    private final FileShardPlacementStorage placements;
    private volatile Predicate<String> relayAllowed = id -> true;

    public void setRelayAllowed(Predicate<String> policy) {
        relayAllowed = Objects.requireNonNull(policy);
    }

    public FileShardUploader(NodeIdentity identity, PeerManager peers, StorageCapacityService capacity,
            FileSpool spool, FileShardPlacementStorage placements) {
        this.identity = Objects.requireNonNull(identity);
        this.peers = Objects.requireNonNull(peers);
        this.capacity = Objects.requireNonNull(capacity);
        this.uploads = capacity.uploads();
        this.spool = Objects.requireNonNull(spool);
        this.placements = Objects.requireNonNull(placements);
    }

    public synchronized Outcome placeNext(String transferId) throws Exception {
        return placeNext(transferId, () -> true);
    }

    public synchronized Outcome placeNext(String transferId, BooleanSupplier allowed) throws Exception {
        Objects.requireNonNull(allowed);
        if (!allowed.getAsBoolean())
            return Outcome.DEFERRED;
        placements.cleanup(System.currentTimeMillis());
        var snapshot = spool.snapshot(transferId);
        if (snapshot.isEmpty())
            return Outcome.NO_PLAN;
        var file = snapshot.get();
        FileManifest manifest = file.manifest();
        if (file.direction() != FileSpool.Direction.OUT || file.state() != FileSpool.State.COMPLETE
                || !manifest.sourceId().equals(identity.nodeId()))
            return Outcome.NO_PLAN;
        if (manifest.chunkCount() == 0)
            return Outcome.NO_PLAN;
        if (!placements.eligible(manifest))
            return Outcome.DEFERRED;

        var candidates = candidates(manifest);
        long now = System.currentTimeMillis();
        var plan = FileShardPlanner.choose(manifest, placements.confirmed(manifest),
                placements.active(transferId, now), candidates, now);
        if (plan.isEmpty())
            return Outcome.NO_PLAN;
        var selected = plan.get();
        if (!relayAllowed.test(selected.relayId()))
            return Outcome.DEFERRED;
        var digest = new FileShardHeader.Digest(selected.range());
        for (int first = selected.range().firstChunk(); first < selected.range().endExclusive();) {
            if (Thread.currentThread().isInterrupted())
                throw new InterruptedException();
            if (!allowed.getAsBoolean())
                return Outcome.DEFERRED;
            int count = Math.min(FileProgressStorage.DIRECT_WINDOW, selected.range().endExclusive() - first);
            for (byte[] ciphertext : spool.readCiphertextBatch(transferId, first, count)) {
                if (Thread.currentThread().isInterrupted())
                    throw new InterruptedException();
                if (!allowed.getAsBoolean())
                    return Outcome.DEFERRED;
                digest.add(first++, ciphertext);
            }
        }
        now = System.currentTimeMillis();
        long retention = selected.retentionMillis();
        long headerLifetime = retention - CLOCK_TOLERANCE;
        if (headerLifetime < FileShardPlanner.MIN_RETENTION)
            return Outcome.NO_PLAN;
        var header = FileShardHeader.create(identity, manifest, UUID.randomUUID().toString(),
                selected.relayId(), selected.range(), now, now + headerLifetime, digest.finish());
        if (!allowed.getAsBoolean() || !relayAllowed.test(selected.relayId())
                || !placements.begin(manifest, header, now))
            return Outcome.DEFERRED;
        return upload(header, retention, allowed);
    }

    private Outcome upload(FileShardHeader header, long retention, BooleanSupplier allowed) throws Exception {
        String relay = header.relayId(), reservation = header.reservationId();
        boolean reserved = false, commitIntent = false, reserveAttempted = false;
        try {
            if (!allowed.getAsBoolean() || !relayAllowed.test(relay) || !placements.eligible(header)) {
                placements.forgetUncommitted(reservation);
                return Outcome.DEFERRED;
            }
            if (System.currentTimeMillis() > header.createdAt() + CLOCK_TOLERANCE) {
                placements.forgetUncommitted(reservation);
                return Outcome.DEFERRED;
            }
            reserveAttempted = true;
            var reserve = await(uploads.reserve(relay, header.destinationId(), RelayStorage.Kind.FILE,
                    header.range().objectBytes(), retention, reservation));
            if (!reserve.accepted()) {
                placements.forgetUncommitted(reservation);
                return Outcome.REFUSED;
            }
            reserved = true;
            long now = System.currentTimeMillis();
            long deadline = reserve.uploadDeadline() - CLOCK_TOLERANCE;
            if (reserve.uploadDeadline() > reserve.expiresAt()
                    || reserve.expiresAt() < header.expiresAt()
                    || reserve.expiresAt() > header.expiresAt() + REQUEST_MARGIN + 2 * CLOCK_TOLERANCE
                    || deadline <= now || deadline > now + RelayStorage.UPLOAD_WINDOW_MILLIS + CLOCK_TOLERANCE) {
                return abandon(header);
            }
            if (!mayUpload(header, deadline, allowed))
                return abandon(header);
            if (!await(uploads.append(relay, reservation, 0, header.encode())).accepted())
                return abandon(header);
            var digest = new FileShardHeader.Digest(header.range());
            for (int index = header.range().firstChunk(); index < header.range().endExclusive();) {
                if (!mayUpload(header, deadline, allowed))
                    return abandon(header);
                int count = Math.min(FileProgressStorage.DIRECT_WINDOW, header.range().endExclusive() - index);
                for (byte[] ciphertext : spool.readCiphertextBatch(header.transferId(), index, count)) {
                    if (!mayUpload(header, deadline, allowed))
                        return abandon(header);
                    digest.add(index, ciphertext);
                    int storageIndex = index++ - header.range().firstChunk() + 1;
                    if (!await(uploads.append(relay, reservation, storageIndex, ciphertext)).accepted())
                        return abandon(header);
                }
            }
            if (!digest.verifies(header))
                return abandon(header);
            if (!mayUpload(header, deadline, allowed)
                    || !placements.markCommitting(reservation, System.currentTimeMillis()))
                return abandon(header);
            commitIntent = true;
            if (!await(uploads.commit(relay, reservation)).accepted())
                return Outcome.UNCERTAIN;
            return placements.markStored(reservation) ? Outcome.STORED : Outcome.UNCERTAIN;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw exception;
        } catch (ExecutionException | TimeoutException exception) {
            if (reserved && !commitIntent)
                return abandon(header);
            return Outcome.UNCERTAIN;
        } catch (Exception exception) {
            if (!commitIntent && reserved) {
                try {
                    abandon(header);
                } catch (Exception cleanup) {
                    exception.addSuppressed(cleanup);
                }
            } else if (!reserveAttempted) {
                try {
                    placements.forgetUncommitted(reservation);
                } catch (Exception cleanup) {
                    exception.addSuppressed(cleanup);
                }
            }
            throw exception;
        }
    }

    private boolean mayUpload(FileShardHeader header, long deadline, BooleanSupplier allowed) throws Exception {
        if (Thread.currentThread().isInterrupted())
            throw new InterruptedException();
        return allowed.getAsBoolean() && System.currentTimeMillis() < deadline && placements.eligible(header);
    }

    private Outcome abandon(FileShardHeader header) throws Exception {
        try {
            if (await(uploads.cancel(header.relayId(), header.reservationId())).accepted()) {
                placements.forgetUncommitted(header.reservationId());
                return Outcome.REFUSED;
            }
            return Outcome.UNCERTAIN;
        } catch (ExecutionException | TimeoutException exception) {
            return Outcome.UNCERTAIN;
        }
    }

    private List<FileShardPlanner.Candidate> candidates(FileManifest manifest) throws InterruptedException {
        var ids = new ArrayList<>(peers.getConnectedPeerIds());
        ids.removeIf(
                id -> id.equals(identity.nodeId()) || id.equals(manifest.destinationId()) || !relayAllowed.test(id));
        Collections.shuffle(ids);
        var queries = ids.stream().limit(FileShardPlanner.MAX_CANDIDATES)
                .map(id -> capacity.query(id).handle((value, error) -> error == null && value != null
                        ? new FileShardPlanner.Candidate(id, value)
                        : null))
                .toList();
        try {
            CompletableFuture.allOf(queries.toArray(CompletableFuture[]::new)).get(6, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException ignored) {
        }
        return queries.stream().filter(nonnullValue -> Objects.requireNonNull(nonnullValue).isDone())
                .filter(future -> !future.isCompletedExceptionally()
                        && !future.isCancelled()).<FileShardPlanner.Candidate>map(future -> future.getNow(null))
                .filter(Objects::nonNull)
                .collect(Collectors.<FileShardPlanner.Candidate>toUnmodifiableList());
    }

    private static RelayUploadService.Result await(CompletableFuture<RelayUploadService.Result> future)
            throws InterruptedException, ExecutionException, TimeoutException {
        return future.get(12, TimeUnit.SECONDS);
    }
}
