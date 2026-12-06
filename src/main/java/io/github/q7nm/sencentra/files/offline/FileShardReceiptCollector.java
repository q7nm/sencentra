package io.github.q7nm.sencentra.files.offline;

import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.network.relay.RelayReceiptService;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

public final class FileShardReceiptCollector {

    private final String localId;
    private final FileSpool spool;
    private final FileShardPlacementStorage placements;
    private final RelayReceiptService receipts;

    public record Page(String nextCursor, int changed) {
    }

    public FileShardReceiptCollector(String localId, FileSpool spool,
            FileShardPlacementStorage placements, RelayReceiptService receipts) {
        this.localId = Objects.requireNonNull(localId);
        this.spool = Objects.requireNonNull(spool);
        this.placements = Objects.requireNonNull(placements);
        this.receipts = Objects.requireNonNull(receipts);
    }

    public synchronized Page collect(String relayId, String cursor) throws Exception {
        var page = receipts.listFiles(relayId, cursor).get(12, TimeUnit.SECONDS);
        int changed = 0;
        for (var receipt : page) {
            if (Thread.currentThread().isInterrupted())
                throw new InterruptedException();
            try {
                var snapshot = spool.snapshot(receipt.header().transferId());
                if (snapshot.isEmpty() || snapshot.get().direction() != FileSpool.Direction.OUT
                        || snapshot.get().state() != FileSpool.State.COMPLETE)
                    continue;
                if (placements.acceptReceipt(localId, relayId, snapshot.get().manifest(), receipt,
                        System.currentTimeMillis()))
                    changed++;
            } catch (GeneralSecurityException | IOException | IllegalArgumentException exception) {
                System.err.println("[sencentra] File receipt rejected: " + exception.getClass().getSimpleName());
            }
        }
        return new Page(page.size() == RelayStorage.DOWNLOAD_PAGE_SIZE
                ? page.getLast().header().reservationId()
                : null, changed);
    }
}
