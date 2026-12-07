package io.github.q7nm.sencentra;

import java.sql.SQLException;
import java.util.UUID;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

final class FileSpoolFixtures {

    private FileSpoolFixtures() {
    }

    static void recordAcceptance(DatabaseManager database, FileManifest manifest) throws SQLException {
        var messages = new MessageStorage(database);
        long now = System.currentTimeMillis();
        var offer = new Message(manifest.transferId(), manifest.sourceId(), manifest.destinationId(), new byte[] { 1 },
                new byte[] { 2 }, now, "RECEIVED", false, true);
        boolean recorded = messages.recordFileOffer(offer, manifest.createdAt(), null);
        var decision = new Message(UUID.randomUUID().toString(), manifest.destinationId(), manifest.sourceId(),
                new byte[0], new byte[] { 2 }, now, "QUEUED", false, true);
        if (!recorded || !messages.recordFileDecision(decision, manifest.transferId(), true))
            throw new AssertionError("Incoming spool fixture was not accepted");
    }
}
