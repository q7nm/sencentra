package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Random;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.backup.BackupService;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.storage.FileStoragePolicy;
import io.github.q7nm.sencentra.identity.IdentityManager;
import io.github.q7nm.sencentra.identity.IdentityStorage;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;
import io.github.q7nm.sencentra.storage.maintenance.StorageMaintenance;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

@Tag("component")
@Tag("storage-maintenance")
@Timeout(180)
final class StorageMaintenanceTest {

    private static void record(DatabaseManager db, HistoryEncryptionService history, FileManifest manifest,
            boolean delivered) throws Exception {
        try (var c = db.getConnection();
                var m = c.prepareStatement(
                        """
                                INSERT INTO messages(message_id,source_id,destination_id,encrypted_payload,created_at,status,control,file_offer_record,attachment_metadata)
                                VALUES (?,?,?,X'',?,'DELIVERED',1,1,?)
                                """);
                var f = c.prepareStatement(
                        """
                                INSERT INTO file_offers(transfer_id,source_id,destination_id,state,created_at,delivered,next_chunk)
                                VALUES (?,?,?,'ACCEPTED',?,?,?)
                                """)) {
            m.setString(1, manifest.transferId());
            m.setString(2, manifest.sourceId());
            m.setString(3, manifest.destinationId());
            m.setLong(4, manifest.createdAt());
            m.setBytes(5, history.encrypt(new FileAttachmentMetadata(manifest, "caption", null).encode(),
                    manifest.transferId(), manifest.sourceId(), manifest.destinationId()));
            m.executeUpdate();
            f.setString(1, manifest.transferId());
            f.setString(2, manifest.sourceId());
            f.setString(3, manifest.destinationId());
            f.setLong(4, manifest.createdAt());
            f.setInt(5, delivered ? 1 : 0);
            f.setInt(6, delivered ? manifest.chunkCount() : 0);
            f.executeUpdate();
        }
    }

    private static void sql(DatabaseManager db, String statement) throws Exception {
        try (var c = db.getConnection(); var q = c.createStatement()) {
            q.executeUpdate(statement);
        }
    }

    @Test
    void accountsForDiskAndMaintainsIdleDatabase(@TempDir Path root) throws Exception {
        Path profile = Files.createDirectory(root.resolve("profile")),
                keys = Files.createDirectory(profile.resolve("keys"));
        char[] password = "storage-maintenance-password".toCharArray();
        try (var vault = new VaultManager(keys.resolve("vault.bin"))) {
            vault.create(password);
            Path identityFile = keys.resolve("identity.bin");
            var identity = new IdentityManager(new IdentityStorage(vault, identityFile)).createIdentity();
            String local = identity.nodeId(), peer = "b".repeat(64), owner = "c".repeat(64);
            var db = new DatabaseManager(profile.resolve("sencentra.db"));
            db.initializeRuntime();
            var relay = new RelayStorage(db, new SettingsStorage(db));
            var messages = new MessageStorage(db);
            try (var spool = FileSpool.open(db, local, vault);
                    var history = new HistoryEncryptionService(vault.deriveKey("history"));
                    var backups = new BackupService(db, identityFile, profile, local, vault)) {
                var storage = new StorageMaintenance(db, spool, backups, () -> {
                });
                byte[] data = new byte[300000];
                new Random(27).nextBytes(data);
                var exported = spool.prepareOutgoing(data, "exported.bin", peer, "application/octet-stream",
                        FileWorkProgress.NONE);
                var unsaved = spool.prepareOutgoing(data, "unsaved.bin", peer, "application/octet-stream",
                        FileWorkProgress.NONE);
                var active = spool.prepareOutgoing(data, "active.bin", peer, "application/octet-stream",
                        FileWorkProgress.NONE);
                record(db, history, exported, true);
                record(db, history, unsaved, true);
                record(db, history, active, false);
                Path output = root.resolve("exported.bin");
                spool.export(exported.transferId(), output, FileWorkProgress.NONE);
                String message = UUID.randomUUID().toString();
                messages.saveMessage(new Message(message, local, peer, new byte[0],
                        history.encrypt(new MessageContent("history retained", null).encode(), message, local, peer),
                        System.currentTimeMillis(), "DELIVERED", false, false));
                var reservation = relay
                        .reserve(owner, peer, RelayStorage.Kind.MESSAGE, 3, 60000, UUID.randomUUID().toString())
                        .orElseThrow();
                assertTrue(relay.append(owner, reservation.id(), 0, new byte[] { 1, 2, 3 })
                        && relay.commit(owner, reservation.id(), local), "Relay fixture");
                var before = storage.report();
                assertTrue(before.localTransfers() == 3 && before.localStoredBytes() == spool.usage().storedBytes()
                        && before.relayMessageBytes() == 3 && before.relayReservations() == 1
                        && before.historyPayloadBytes() > 0 && before.profileOtherBytes() > 0
                        && before.automaticBackups().files() == 0, "Storage accounting");
                try {
                    storage.clean(Long.MAX_VALUE, true, false);
                    throw new AssertionError("Unconfirmed cleanup");
                } catch (IllegalArgumentException expected) {
                }
                assertTrue(storage.clean(0, true, true).transfers() == 0, "Age filter");
                spool.setPolicy(new FileStoragePolicy(0, 0, 0));
                assertTrue(spool.usage().transfers() == 3, "Lower quota deleted files");
                try {
                    spool.prepareOutgoing(data, "forbidden.bin", peer, "application/octet-stream",
                            FileWorkProgress.NONE);
                    throw new AssertionError("Quota ignored");
                } catch (IOException expected) {
                }
                spool.setPolicy(FileStoragePolicy.defaults());
                var cleaned = storage.clean(Long.MAX_VALUE, false, true);
                assertTrue(cleaned.transfers() == 1 && cleaned.releasedBytes() > data.length
                        && spool.snapshot(exported.transferId()).isEmpty() && Files.size(output) == data.length
                        && spool.snapshot(unsaved.transferId()).isPresent(), "Exported-only cleanup");
                assertTrue(storage.clean(Long.MAX_VALUE, true, true).transfers() == 1
                        && spool.snapshot(unsaved.transferId()).isEmpty()
                        && spool.snapshot(active.transferId()).isPresent(), "Cleanup touched active transfer");
                assertTrue(messages.findAttachment(exported.transferId()).isPresent()
                        && messages.findAttachment(unsaved.transferId()).isPresent()
                        && messages.findMessageById(message).isPresent(), "History removed");
                assertTrue(storage.report().relayMessageBytes() == 3, "Relay data removed");
                assertTrue(!storage.optimizeIfIdle(), "Automatic maintenance ran during an active transfer");
                try {
                    storage.optimize(true);
                    throw new AssertionError("Optimized during active transfer");
                } catch (IllegalStateException expected) {
                }
                sql(db, "UPDATE file_offers SET delivered=1 WHERE transfer_id='" + active.transferId() + "'");
                assertTrue(storage.clean(Long.MAX_VALUE, true, true).transfers() == 1, "Delivered cleanup");
                long huge = Math.addExact(Files.getFileStore(profile).getUsableSpace(), 1024 * 1024L);
                String id = UUID.randomUUID().toString();
                long future = System.currentTimeMillis() + 60000;
                sql(db, "INSERT INTO relay_reservations(reservation_id,owner_id,destination_id,kind,reserved_bytes,upload_deadline,expires_at) VALUES('"
                        + id + "','" + owner + "','" + peer + "','MESSAGE'," + huge + "," + future + "," + future
                        + ")");
                try {
                    spool.prepareOutgoing(data, "disk-reserve.bin", peer, "application/octet-stream",
                            FileWorkProgress.NONE);
                    throw new AssertionError("Local reservation ignored relay outstanding");
                } catch (IOException expected) {
                }
                sql(db, "DELETE FROM relay_reservations WHERE reservation_id='" + id + "'");
                sql(db, "INSERT INTO file_spools(transfer_id,source_id,destination_id,direction,state,sealed_metadata,reserved_bytes,stored_bytes) VALUES('"
                        + id + "','" + local + "','" + peer + "','OUT','PREPARING',X'01'," + huge + ",1)");
                assertTrue(relay.capacity().available() == 0, "Relay capacity ignored local outstanding");
                sql(db, "DELETE FROM file_spools WHERE transfer_id='" + id + "'");
                long logicalBytes;
                try (var c = db.getConnection();
                        var query = c.createStatement();
                        var row = query.executeQuery(
                                "SELECT page_count * page_size FROM pragma_page_count(), pragma_page_size()")) {
                    assertTrue(row.next(), "Missing database page statistics");
                    logicalBytes = row.getLong(1);
                }
                if (Files.getFileStore(profile).getUsableSpace() > FileStoragePolicy.DISK_RESERVE + 3 * logicalBytes) {
                    assertTrue(
                            storage.optimizeIfIdle() && messages.findMessageById(message).isPresent()
                                    && storage.report().relayMessageBytes() == 3,
                            "Statistics maintenance damaged stored data");
                    var optimization = storage.optimize(true);
                    assertTrue(
                            optimization.afterBytes() <= optimization.beforeBytes()
                                    && storage.report().relayMessageBytes() == 3
                                    && messages.findMessageById(message).isPresent(),
                            "Optimization damaged stored data");
                }
            }
        } finally {
            Arrays.fill(password, '\0');
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(p);
            }
        }
    }
}
