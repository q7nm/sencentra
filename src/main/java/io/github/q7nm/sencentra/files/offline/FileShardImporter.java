package io.github.q7nm.sencentra.files.offline;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.network.relay.RelayDownloadService;
import io.github.q7nm.sencentra.network.relay.RelayReceiptService;
import io.github.q7nm.sencentra.network.relay.StorageCapacityService;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class FileShardImporter {

    private static final long MAX_OBJECT_BYTES = FileShardHeader.ENCODED_BYTES
            + (long) FileShardHeader.MAX_CHUNKS * (FileManifest.CHUNK_BYTES
                    + FileManifest.CHUNK_OVERHEAD);
    private static final long LEASE_MARGIN = 45_000;

    public enum Outcome {

        IMPORTED, DEFERRED, RECEIPT_PENDING
    }

    private final NodeIdentity identity;
    private final FileSpool spool;
    private final FileShardImportStorage imports;
    private final RelayDownloadService downloads;
    private final RelayReceiptService receipts;

    public FileShardImporter(NodeIdentity identity, FileSpool spool,
            FileShardImportStorage imports, StorageCapacityService capacity) {
        this.identity = Objects.requireNonNull(identity);
        this.spool = Objects.requireNonNull(spool);
        this.imports = Objects.requireNonNull(imports);
        this.downloads = Objects.requireNonNull(capacity).downloads();
        this.receipts = capacity.receipts();
    }

    public synchronized Outcome importObject(String relayId, RelayStorage.StoredObject object) throws Exception {
        return importObject(relayId, object, () -> {
        });
    }

    public synchronized Outcome importObject(String relayId, RelayStorage.StoredObject object, Runnable changed)
            throws Exception {
        Objects.requireNonNull(changed);
        long now = System.currentTimeMillis();
        imports.cleanup(now);
        if (object.kind() != RelayStorage.Kind.FILE || object.bytes() > MAX_OBJECT_BYTES
                || object.bytes() <= FileShardHeader.ENCODED_BYTES || object.chunkCount() < 2
                || object.chunkCount() > FileShardHeader.MAX_CHUNKS + 1
                || object.expiresAt() <= now
                || object.expiresAt() - now > FileShardHeader.MAX_RETENTION + FileShardPlacementStorage.CLOCK_MARGIN)
            throw new GeneralSecurityException("Invalid offline file object");

        var existing = imports.find(object.id(), now);
        if (existing.isPresent()) {
            var receipt = existing.get();
            validateObject(receipt.header(), relayId, object);
            if (!imports.canSubmit(receipt, now))
                return Outcome.DEFERRED;
            return submit(receipt);
        }

        var header = FileShardHeader.decode(fetch(relayId, object.id(), 0));
        validateObject(header, relayId, object);
        var snapshot = spool.snapshot(header.transferId());
        if (snapshot.isEmpty() || snapshot.get().direction() != FileSpool.Direction.IN
                || !imports.eligible(header))
            return Outcome.DEFERRED;
        var manifest = snapshot.get().manifest();
        header.verifyFor(manifest, relayId, object.id(), System.currentTimeMillis());
        var digest = new FileShardHeader.Digest(header.range());
        for (int i = header.range().firstChunk(); i < header.range().endExclusive(); i++) {
            if (!active(header))
                return Outcome.DEFERRED;
            byte[] data = fetch(relayId, object.id(), i - header.range().firstChunk() + 1);
            digest.add(i, data);
            if (!active(header))
                return Outcome.DEFERRED;
            if (spool.appendIncoming(header.transferId(), i, data))
                changed.run();
        }
        if (!digest.verifies(header))
            throw new GeneralSecurityException("Offline shard hash mismatch");
        if (!active(header))
            return Outcome.DEFERRED;
        if (spool.receivedChunks(header.transferId()).cardinality() == manifest.chunkCount())
            spool.complete(header.transferId());
        var receipt = FileShardReceipt.create(identity, header);
        if (!imports.remember(receipt, System.currentTimeMillis()))
            return Outcome.DEFERRED;
        return submit(receipt);
    }

    private boolean active(FileShardHeader header) throws Exception {
        if (Thread.currentThread().isInterrupted())
            throw new InterruptedException();
        return header.expiresAt() > System.currentTimeMillis() && imports.eligible(header);
    }

    private void validateObject(FileShardHeader header, String relayId, RelayStorage.StoredObject object)
            throws GeneralSecurityException {
        header.verify();
        if (!identity.nodeId().equals(header.destinationId()) || !relayId.equals(header.relayId())
                || !object.id().equals(header.reservationId()) || !object.ownerId().equals(header.sourceId())
                || !header.matchesObject(object.bytes(), object.chunkCount())
                || header.expiresAt() > object.expiresAt() || object.expiresAt() - header.expiresAt() > LEASE_MARGIN)
            throw new GeneralSecurityException("Offline file object context mismatch");
    }

    private byte[] fetch(String relayId, String id, int index) throws Exception {
        if (Thread.currentThread().isInterrupted())
            throw new InterruptedException();
        return downloads.fetch(relayId, id, index).get(12, TimeUnit.SECONDS)
                .orElseThrow(() -> new IOException("Missing offline file chunk"));
    }

    private Outcome submit(FileShardReceipt receipt) throws Exception {
        if (!imports.canSubmit(receipt, System.currentTimeMillis()))
            return Outcome.DEFERRED;
        try {
            return receipts.submitFile(receipt.header().relayId(), receipt).get(12, TimeUnit.SECONDS)
                    ? Outcome.IMPORTED
                    : Outcome.RECEIPT_PENDING;
        } catch (ExecutionException | TimeoutException exception) {
            return Outcome.RECEIPT_PENDING;
        }
    }
}
