package io.github.q7nm.sencentra;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.identity.IdentityManager;
import io.github.q7nm.sencentra.identity.IdentityStorage;
import io.github.q7nm.sencentra.messaging.MessagingService;
import io.github.q7nm.sencentra.messaging.HistoryExport;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.routing.DataRoutingService;
import io.github.q7nm.sencentra.routing.RoutingTable;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.directory.ContactStorage;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.ConversationState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public final class ConversationManagementCheck {
        private static void check(boolean value, String message) {
                if (!value)
                        throw new AssertionError(message);
        }

        private static void checkGroupedConversations(Path path) throws Exception {
                String local = "a".repeat(64), peer = "b".repeat(64), other = "c".repeat(64);
                var db = new DatabaseManager(path);
                db.initialize();
                var storage = new MessageStorage(db);
                try (var connection = db.getConnection();
                                var insert = connection.prepareStatement("""
                                                INSERT INTO messages(message_id,source_id,destination_id,
                                                    encrypted_payload,local_payload,created_at,status,unread,control,
                                                    file_offer_record,attachment_metadata)
                                                VALUES(?,?,?,?,?,?,?,?,?,?,?)
                                                """)) {
                        insertConversationMessage(insert, "z-first", peer, local, 100, "RECEIVED", true, false,
                                        false, new byte[] { 1 });
                        insertConversationMessage(insert, "a-latest", local, peer, 100, "DELIVERED", false, false,
                                        false, new byte[] { 1 });
                        insertConversationMessage(insert, "old-import", peer, local, 90, "RECEIVED", true, false,
                                        false, new byte[] { 1 });
                        insertConversationMessage(insert, "hidden-control", peer, local, 200, "RECEIVED", false, true,
                                        false, new byte[] { 1 });
                        insertConversationMessage(insert, "deleted", peer, local, 300, "DELETED", false, false,
                                        false, null);
                        insertConversationMessage(insert, "hidden-payload", peer, local, 400, "RECEIVED", true, false,
                                        false, null);
                        insertConversationMessage(insert, "visible-attachment", other, local, 100, "RECEIVED", true,
                                        true, true, null);
                        insertConversationMessage(insert, "self", local, local, 80, "RECEIVED", true, false,
                                        false, new byte[] { 1 });
                        insertConversationMessage(insert, "foreign", other, peer, 500, "RECEIVED", true, false,
                                        false, new byte[] { 1 });
                }
                var chats = storage.findConversations(local, 10, 0);
                check(chats.size() == 3 && chats.getFirst().peerId().equals(other),
                                "Equal conversation timestamp must use rowid");
                check(chats.getFirst().lastMessage().messageId().equals("visible-attachment")
                                && chats.getFirst().lastHistory().attachment().isPresent(),
                                "Visible attachment was excluded");
                var chat = chats.get(1);
                check(chat.peerId().equals(peer) && chat.lastMessage().messageId().equals("a-latest")
                                && chat.unreadCount() == 2, "Latest row or total unread count changed");
                check(chats.getLast().peerId().equals(local) && chats.getLast().unreadCount() == 1,
                                "Self conversation duplicated");
                storage.setConversationState(local, peer, ConversationState.PINNED);
                check(storage.findConversations(local, 1, 0).getFirst().peerId().equals(peer),
                                "Pin ordering changed");
                check(storage.findConversations(local, 1, 1).getFirst().peerId().equals(other),
                                "Pagination changed");
                check(storage.findConversationsPrefix(local, 2, false, Set.of(local)).get(1).peerId().equals(local),
                                "Priority ordering changed");
                storage.setConversationState(local, peer, ConversationState.ARCHIVED);
                check(storage.findConversations(local, 10, 0).size() == 2
                                && storage.findConversations(local, 10, 0, true).getFirst().unreadCount() == 2,
                                "Archive filter changed");
                check(storage.searchConversations(local, peer, 10, 0).getFirst().lastMessage().messageId()
                                .equals("a-latest"), "Archived conversation search changed");
        }

        private static void insertConversationMessage(PreparedStatement insert, String id, String source,
                        String destination, long createdAt, String status, boolean unread, boolean control,
                        boolean attachment, byte[] payload) throws SQLException {
                insert.setString(1, id);
                insert.setString(2, source);
                insert.setString(3, destination);
                insert.setBytes(4, attachment || "DELETED".equals(status) ? new byte[0] : new byte[] { 1 });
                insert.setBytes(5, payload);
                insert.setLong(6, createdAt);
                insert.setString(7, status);
                insert.setBoolean(8, unread);
                insert.setBoolean(9, control);
                insert.setBoolean(10, attachment);
                insert.setBytes(11, attachment ? new byte[] { 1 } : null);
                insert.executeUpdate();
        }

        public static void main(String[] args) throws Exception {
                Path root = Files.createTempDirectory("sencentra-chat-management-");
                char[] password = "conversation-password".toCharArray();
                try (var vault = new VaultManager(root.resolve("local/vault.bin"));
                                var senderVault = new VaultManager(root.resolve("sender/vault.bin"))) {
                        checkGroupedConversations(root.resolve("grouped.db"));
                        vault.create(password);
                        senderVault.create(password);
                        var identity = new IdentityManager(
                                        new IdentityStorage(vault, root.resolve("local/identity.bin")))
                                        .createIdentity();
                        var sender = new IdentityManager(
                                        new IdentityStorage(senderVault, root.resolve("sender/identity.bin")))
                                        .createIdentity();
                        String local = identity.nodeId(), peer = sender.nodeId(), other = "c".repeat(64);
                        var db = new DatabaseManager(root.resolve("local/sencentra.db"));
                        db.initialize();
                        var storage = new MessageStorage(db);
                        var contacts = new ContactStorage(db);
                        contacts.add(peer, "Contact");
                        var stats = new NetworkStatistics();
                        var routing = new DataRoutingService(local, new PeerManager(new ConnectionManager(), local),
                                        new RoutingTable(local, stats), p -> {
                                        }, stats);
                        var receiver = new OfflineEncryptionService(identity, vault);
                        var encryptor = new OfflineEncryptionService(sender, senderVault);
                        var bundle = receiver.publicBundle();
                        try (var history = new HistoryEncryptionService(vault.deriveKey("history"));
                                        var spool = FileSpool.open(db, local, vault)) {
                                var messaging = new MessagingService(identity, p -> Optional.empty(), routing,
                                                new PeerStorage(db), storage,
                                                new EncryptionService(), history, new MessageSignatureService(),
                                                new ObjectMapper());
                                String incoming = UUID.randomUUID().toString();
                                var envelope = encryptor.encrypt(incoming, local, System.currentTimeMillis(),
                                                new MessageContent("original incoming", null).encode(), bundle);
                                messaging.importOfflineMessage(envelope, receiver);
                                messaging.setConversationState(peer, ConversationState.PINNED);
                                check(messaging.archivedUnreadCount() == 0, "Pinned unread included in archive");
                                Thread.sleep(5);
                                String untouched = messaging.enqueueMessage(other, "other conversation");
                                var chats = messaging.getConversations(10, 0);
                                check(chats.size() == 2 && chats.getFirst().peerId().equals(peer)
                                                && chats.getFirst().pinned(),
                                                "Pinned ordering");
                                check(messaging.getConversations(1, 1).getFirst().peerId().equals(other),
                                                "Pinned pagination");
                                messaging.setConversationState(peer, ConversationState.ARCHIVED);
                                check(new MessageStorage(db).conversationState(peer) == ConversationState.ARCHIVED,
                                                "Archive persistence");
                                check(messaging.getConversations(10, 0).size() == 1, "Archive still in main list");
                                var archived = messaging.getConversations(10, 0, true);
                                check(archived.size() == 1 && archived.getFirst().archived()
                                                && !archived.getFirst().pinned()
                                                && archived.getFirst().unreadCount() == 1, "Archive state");
                                check(messaging.archivedUnreadCount() == 1, "Archived unread aggregate");
                                check(messaging.searchHistory(null, "original incoming", 10, null).hits().size() == 1,
                                                "Archived search");
                                messaging.importOfflineMessage(envelope, receiver);
                                check(messaging.conversationState(peer) == ConversationState.ARCHIVED,
                                                "Duplicate unarchived");
                                check(messaging.archivedUnreadCount() == 1, "Duplicate changed archived unread count");
                                String fresh = UUID.randomUUID().toString();
                                var next = encryptor.encrypt(fresh, local, System.currentTimeMillis(),
                                                new MessageContent("new incoming", null).encode(), bundle);
                                messaging.importOfflineMessage(next, receiver);
                                check(messaging.conversationState(peer) == ConversationState.NORMAL
                                                && messaging.getConversations(10, 0, true).isEmpty(),
                                                "Incoming did not unarchive");
                                check(messaging.archivedUnreadCount() == 0, "Unarchived messages counted");
                                messaging.setConversationState(peer, ConversationState.ARCHIVED);
                                check(messaging.archivedUnreadCount() == 2, "Multiple archived unread messages");
                                String queued = messaging.enqueueMessage(peer, "queued original", null, true);
                                check(messaging.conversationState(peer) == ConversationState.NORMAL,
                                                "Outgoing did not unarchive");
                                check(messaging.archivedUnreadCount() == 0, "Outgoing unarchive retained counter");
                                check(!storage.findMessageById(incoming).orElseThrow().unread()
                                                && !storage.findMessageById(fresh).orElseThrow().unread(),
                                                "Reply did not clear previous unread");
                                check(messaging.getConversations(10, 0).stream()
                                                .filter(chat -> chat.peerId().equals(peer))
                                                .findFirst().orElseThrow().unreadCount() == 0, "Reply unread counter");
                                messaging.editMessage(peer, queued, "queued edited");
                                messaging.markRead(peer, List.of(incoming, fresh));
                                messaging.queuePendingReadReceipt();
                                var manifest = spool.prepareOutgoing(new byte[] { 1, 2, 3 }, "attachment.bin", peer,
                                                "application/octet-stream");
                                byte[] key = spool.copyFileKey(manifest.transferId());
                                try {
                                        messaging.queueFileOffer(manifest, key, "file caption", incoming);
                                } finally {
                                        Arrays.fill(key, (byte) 0);
                                }
                                check(storage.findFileOffer(manifest.transferId()).isPresent(), "Active file missing");
                                messaging.setConversationState(peer, ConversationState.PINNED);
                                check(messaging.archivedUnreadCount() == 0, "Pinned unread included in archive");
                                try {
                                        messaging.clearHistory(peer, false);
                                        throw new AssertionError("Unconfirmed clearance");
                                } catch (IllegalArgumentException expected) {
                                }
                                check(messaging.getConversationHistory(peer, 20).size() == 4,
                                                "Unconfirmed history changed");
                                check(messaging.clearHistory(peer, true) == 4, "Clear count");
                                check(messaging.getConversationHistory(peer, 20).isEmpty(), "History survived");
                                check(messaging.conversationState(peer) == ConversationState.NORMAL, "State survived");
                                check(messaging.searchHistory(peer, "incoming", 10, null).hits().isEmpty(),
                                                "Search retained deleted history");
                                Path exported = root.resolve("empty.json");
                                check(messaging.exportHistory(peer, exported, HistoryExport.Format.JSON, true)
                                                .messages() == 0, "Export retained history");
                                check(storage.findMessageById(untouched).orElseThrow().status().equals("QUEUED"),
                                                "Other chat changed");
                                check(contacts.find(peer).isPresent(), "Contact removed");
                                check(storage.findPendingRead(local).isEmpty(), "Read flags survived");
                                check(storage.findEdit(queued).isEmpty(), "Edit survived");
                                for (String id : List.of(incoming, fresh, queued, manifest.transferId())) {
                                        var marker = storage.findMessageById(id).orElseThrow();
                                        check(marker.deleted() && marker.localPayload() == null
                                                        && marker.encryptedPayload().length == 0,
                                                        "Missing deletion marker");
                                }
                                check(spool.snapshot(manifest.transferId()).isEmpty()
                                                && storage.findFileOffer(manifest.transferId()).isEmpty(),
                                                "File copy survived");
                                var pending = storage.pendingControls(local, peer);
                                check(pending.size() == 1, "Stale controls retained or cancellation lost");
                                var cancel = pending.getFirst();
                                byte[] plain = history.decrypt(cancel.localPayload(), cancel.messageId(), local, peer);
                                try (var control = FileControl.decode(plain)) {
                                        check(control.type() == FileControl.Type.CANCEL
                                                        && control.transferId().equals(manifest.transferId()),
                                                        "Wrong cleanup control");
                                } finally {
                                        Arrays.fill(plain, (byte) 0);
                                }
                                messaging.importOfflineMessage(envelope, receiver);
                                messaging.importOfflineMessage(next, receiver);
                                check(messaging.getConversationHistory(peer, 20).isEmpty(),
                                                "Replay resurrected history");
                                check(messaging.getConversations(10, 0).size() == 1, "Cleared chat still listed");
                                String after = UUID.randomUUID().toString();
                                messaging.importOfflineMessage(encryptor.encrypt(after, local,
                                                System.currentTimeMillis(),
                                                new MessageContent("after clearance", null).encode(), bundle),
                                                receiver);
                                check(messaging.getConversationHistory(peer, 20).size() == 1,
                                                "New message rejected after clear");
                                check(storage.findMessageById(after).orElseThrow().unread(),
                                                "Later incoming message marked read");
                        }
                        System.out.println(
                                        "Sencentra conversation pinning, archive and replay-safe history clearance checks passed");
                } finally {
                        Arrays.fill(password, '\0');
                        try (var paths = Files.walk(root)) {
                                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(p);
                        }
                }
        }
}
