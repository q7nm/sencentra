package io.github.q7nm.sencentra;

import io.github.q7nm.sencentra.app.profile.ProfileDetails;
import io.github.q7nm.sencentra.app.profile.ProfileService;
import io.github.q7nm.sencentra.backup.*;
import io.github.q7nm.sencentra.config.ProfileLock;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.identity.*;
import io.github.q7nm.sencentra.messaging.HistoryExport;
import io.github.q7nm.sencentra.messaging.MessagingService;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.routing.RoutingTable;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.vault.*;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.security.GeneralSecurityException;
import java.util.*;

public final class BackupRestoreCheck {
        private interface Checked {
                void run() throws Exception;
        }

        private static void check(boolean value, String message) {
                if (!value)
                        throw new AssertionError(message);
        }

        private static void rejected(Checked action) throws Exception {
                try {
                        action.run();
                        throw new AssertionError("Invalid restore accepted");
                } catch (IOException | SQLException | GeneralSecurityException expected) {
                }
        }

        public static void main(String[] args) throws Exception {
                Path root = Files.createTempDirectory("sencentra-restore-check-");
                char[] password = "backup-password".toCharArray(), newPassword = "recovered-password".toCharArray();
                byte[] recovery = BackupArchive.generateRecoveryKey();
                try (var vault = new VaultManager(root.resolve("source/keys/vault.bin"))) {
                        vault.create(password);
                        Path identityPath = root.resolve("source/keys/identity.bin");
                        var identity = new IdentityManager(new IdentityStorage(vault, identityPath)).createIdentity();
                        String local = identity.nodeId(), peer = "a".repeat(64),
                                        messageId = UUID.randomUUID().toString();
                        byte[] offline = new OfflineEncryptionService(identity, vault).publicBundle().encryptionKey();
                        byte[] text = new MessageContent("authenticated history", null).encode();
                        String incoming = UUID.randomUUID().toString(), queued = UUID.randomUUID().toString();
                        String incomingText = "incoming after restore",
                                        queuedText = "never retransmit restored pending";
                        String profileDescription = "encrypted restored profile";
                        byte[] file = new byte[500000];
                        new Random(7).nextBytes(file);
                        Path sourceFile = Files.write(root.resolve("original.bin"), file);
                        var source = new DatabaseManager(root.resolve("source/sencentra.db"));
                        source.initialize();
                        var profileService = new ProfileService(local,
                                        new SettingsStorage(source), vault, () -> {
                                        });
                        profileService.updateText(profileDescription, "available",
                                        ProfileDetails.Visibility.CONTACTS);
                        String transferId;
                        try (var spool = FileSpool.open(source, local, vault);
                                        var history = new HistoryEncryptionService(vault.deriveKey("history"));
                                        var c = source.getConnection()) {
                                var storage = new MessageStorage(source);
                                storage.importVisibleMessage(new Message(incoming, peer, local,
                                                new byte[] { 1 },
                                                history.encrypt(new MessageContent(incomingText, null).encode(),
                                                                incoming, peer, local),
                                                3, "RECEIVED", true, false));
                                storage.saveMessage(new Message(queued, local, peer, new byte[0],
                                                history.encrypt(new MessageContent(queuedText, null).encode(), queued,
                                                                local, peer),
                                                4, "QUEUED", false, false));
                                var manifest = spool.prepareOutgoing(sourceFile, peer, "application/octet-stream");
                                transferId = manifest.transferId();
                                try (var p = c.prepareStatement(
                                                """
                                                                INSERT INTO messages(message_id,source_id,destination_id,encrypted_payload,local_payload,
                                                                    created_at,status,control,file_offer_record,attachment_metadata)
                                                                VALUES (?,?,?,X'',?,1,'DELIVERED',0,0,NULL),(?,?,?,X'',NULL,2,'DELIVERED',1,1,?)
                                                                """)) {
                                        p.setString(1, messageId);
                                        p.setString(2, local);
                                        p.setString(3, peer);
                                        p.setBytes(4, history.encrypt(text, messageId, local, peer));
                                        p.setString(5, transferId);
                                        p.setString(6, local);
                                        p.setString(7, peer);
                                        p.setBytes(8, history.encrypt(
                                                        new FileAttachmentMetadata(manifest, "", null).encode(),
                                                        transferId,
                                                        local, peer));
                                        p.executeUpdate();
                                }
                                try (var p = c.prepareStatement(
                                                """
                                                                INSERT INTO file_offers(transfer_id,source_id,destination_id,state,created_at,delivered,next_chunk)
                                                                VALUES (?,?,?,'ACCEPTED',2,1,?)
                                                                """)) {
                                        p.setString(1, transferId);
                                        p.setString(2, local);
                                        p.setString(3, peer);
                                        p.setInt(4, manifest.chunkCount());
                                        p.executeUpdate();
                                }
                        }
                        Path archive = root.resolve("copy.sencentrabackup");
                        BackupSnapshot.create(source, identityPath, vault,
                                        new BackupSelection(true, true, true, true, true, true),
                                        root, archive, recovery);
                        Path profile = root.resolve("target");
                        Files.createDirectory(profile);
                        Path sentinel = Files.writeString(profile.resolve("existing"), "old profile");
                        rejected(() -> BackupRestore.restore(archive, profile, password, false));
                        try (var _ = ProfileLock.acquire(profile)) {
                                rejected(() -> BackupRestore.restore(archive, profile, password, true));
                                rejected(() -> {
                                        try (var _ = ProfileLock.acquire(profile)) {
                                        }
                                });
                        }
                        rejected(() -> BackupRestore.restore(archive, profile, newPassword, true));
                        check(Files.readString(sentinel).equals("old profile"), "Existing profile changed on error");
                        byte[] damaged = Files.readAllBytes(archive);
                        damaged[damaged.length - 1] ^= 1;
                        Path invalid = Files.write(root.resolve("invalid.sencentrabackup"), damaged);
                        rejected(() -> BackupRestore.restore(invalid, profile, password, true));
                        check(Files.exists(sentinel), "Existing profile lost on tamper");
                        Path malformed = Files.write(root.resolve("malformed"), new byte[20]);
                        Path malformedArchive = root.resolve("malformed.sencentrabackup");
                        BackupArchive.write(malformed, malformedArchive, vault, null);
                        rejected(() -> BackupRestore.restore(malformedArchive, profile, password, true));
                        check(Files.exists(sentinel), "Existing profile lost on invalid snapshot");
                        BackupRestore.Result restored;
                        try (var guard = ProfileLock.acquire(profile)) {
                                rejected(() -> BackupRestore.restoreLocked(archive, guard, newPassword, null, null,
                                                true));
                                check(Files.readString(sentinel).equals("old profile"),
                                                "Locked restore altered existing profile on failure");
                                restored = BackupRestore.restoreLocked(archive, guard, password, null, null, true);
                                rejected(() -> {
                                        try (var _ = ProfileLock.acquire(profile)) {
                                        }
                                });
                        }
                        check(restored.nodeId().equals(local), "Restored node ID mismatch");
                        check(Files.readString(restored.previousProfile().resolve("existing")).equals("old profile"),
                                        "Previous profile missing");
                        verify(profile, password, local, peer, messageId, text, transferId, file, offline, incoming,
                                        queued,
                                        incomingText, queuedText, profileDescription);
                        rejected(() -> BackupRestore.restore(archive, profile, password, true));
                        Path recovered = root.resolve("recovered");
                        BackupRestore.Result result;
                        try (var guard = ProfileLock.acquire(recovered)) {
                                result = BackupRestore.restoreLocked(archive, guard, null, recovery, newPassword,
                                                false);
                        }
                        check(result.previousProfile() == null && result.nodeId().equals(local),
                                        "Recovery result mismatch");
                        verify(recovered, newPassword, local, peer, messageId, text, transferId, file, offline,
                                        incoming, queued,
                                        incomingText, queuedText, profileDescription);
                        Path interrupted = root.resolve("interrupted");
                        try (var guard = ProfileLock.acquire(interrupted)) {
                                Files.createDirectory(guard.previousProfile());
                                Files.writeString(guard.previousProfile().resolve("marker"), "retained");
                                guard.recoverInterruptedReplacement();
                                check(Files.exists(interrupted.resolve("marker")),
                                                "Interrupted replacement not recovered");
                        }
                        try (var paths = Files.list(root)) {
                                check(paths.noneMatch(
                                                p -> p.getFileName().toString().startsWith(".sencentra-restore-")),
                                                "Restore staging leaked");
                        }
                        System.out.println(
                                        "Sencentra verified offline profile restore, file continuity and replacement checks passed");
                } finally {
                        Arrays.fill(password, '\0');
                        Arrays.fill(newPassword, '\0');
                        Arrays.fill(recovery, (byte) 0);
                        try (var paths = Files.walk(root)) {
                                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(p);
                        }
                }
        }

        private static void verify(Path profile, char[] password, String local, String peer, String messageId,
                        byte[] text,
                        String transferId, byte[] file, byte[] offline, String incoming, String queued,
                        String incomingText, String queuedText, String profileDescription) throws Exception {
                try (var vault = new VaultManager(profile.resolve("keys/vault.bin"))) {
                        vault.unlock(password);
                        var identity = new IdentityStorage(vault, profile.resolve("keys/identity.bin")).load();
                        check(identity.nodeId().equals(local), "Identity changed");
                        check(Arrays.equals(offline,
                                        new OfflineEncryptionService(identity, vault).publicBundle().encryptionKey()),
                                        "Offline key changed");
                        var database = new DatabaseManager(profile.resolve("sencentra.db"));
                        try (var history = new HistoryEncryptionService(vault.deriveKey("history"));
                                        var c = database.getConnection();
                                        var p = c.prepareStatement(
                                                        "SELECT local_payload FROM messages WHERE message_id=?")) {
                                p.setString(1, messageId);
                                try (var rows = p.executeQuery()) {
                                        check(rows.next() && Arrays.equals(text,
                                                        history.decrypt(rows.getBytes(1), messageId, local, peer)),
                                                        "History changed");
                                }
                        }
                        var restoredProfile = new ProfileService(local,
                                        new SettingsStorage(database), vault, () -> {
                                        });
                        check(profileDescription.equals(restoredProfile.get().description()),
                                        "Restored profile changed");
                        var storage = new MessageStorage(database);
                        var received = storage.findMessageById(incoming).orElseThrow();
                        var expired = storage.findMessageById(queued).orElseThrow();
                        check(received.unread() && received.status().equals("RECEIVED")
                                        && received.encryptedPayload().length == 0,
                                        "Restored incoming record invalid");
                        check(expired.status().equals("EXPIRED") && expired.encryptedPayload().length == 0,
                                        "Restored pending record invalid");
                        check(storage.findNextPending(local, Long.MAX_VALUE).isEmpty(), "Restored outbox reactivated");
                        try {
                                storage.importVisibleMessage(received);
                                throw new AssertionError("Incoming import accepted absent wire ciphertext");
                        } catch (IllegalArgumentException expected) {
                        }
                        var statistics = new NetworkStatistics();
                        var routing = new DataRoutingService(local,
                                        new PeerManager(new ConnectionManager(), local),
                                        new RoutingTable(local, statistics), p -> {
                                        }, statistics);
                        try (var history = new HistoryEncryptionService(vault.deriveKey("history"))) {
                                var messaging = new MessagingService(identity, p -> Optional.empty(), routing,
                                                new PeerStorage(database), storage,
                                                new EncryptionService(), history,
                                                new MessageSignatureService(), new ObjectMapper());
                                var conversation = messaging.getConversationHistory(peer, 20);
                                check(conversation.stream()
                                                .anyMatch(m -> m.messageId().equals(incoming)
                                                                && m.text().equals(incomingText) && m.unread()),
                                                "Incoming history unavailable");
                                check(conversation.stream()
                                                .anyMatch(m -> m.messageId().equals(queued)
                                                                && m.text().equals(queuedText)
                                                                && m.status().equals("EXPIRED")),
                                                "Expired history unavailable");
                                check(messaging.getConversations(20, 0).size() == 1, "Restored chat list unavailable");
                                check(messaging.searchHistory(peer, incomingText, 10, null).hits().size() == 1,
                                                "Restored search unavailable");
                                Path exported = profile.resolve("restored-chat.json");
                                messaging.exportHistory(peer, exported, HistoryExport.Format.JSON, true);
                                check(Files.readString(exported).contains(queuedText), "Restored export unavailable");
                        }
                        try (var spool = FileSpool.open(database, local, vault)) {
                                Path output = profile.resolve("exported.bin");
                                spool.export(transferId, output);
                                check(Arrays.equals(file, Files.readAllBytes(output)), "Restored file changed");
                        }
                }
        }
}
