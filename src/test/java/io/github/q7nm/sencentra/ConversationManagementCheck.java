package io.github.q7nm.sencentra;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.identity.*;
import io.github.q7nm.sencentra.messaging.MessagingService;
import io.github.q7nm.sencentra.messaging.HistoryExport;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.routing.*;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.vault.*;
import io.github.q7nm.sencentra.storage.*;
import io.github.q7nm.sencentra.storage.directory.*;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage.ConversationState;
import java.nio.file.*;
import java.util.*;

public final class ConversationManagementCheck {
        private static void check(boolean value, String message) {
                if (!value)
                        throw new AssertionError(message);
        }

        public static void main(String[] args) throws Exception {
                Path root = Files.createTempDirectory("sencentra-chat-management-");
                char[] password = "conversation-password".toCharArray();
                try (var vault = new VaultManager(root.resolve("local/vault.bin"));
                                var senderVault = new VaultManager(root.resolve("sender/vault.bin"))) {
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
