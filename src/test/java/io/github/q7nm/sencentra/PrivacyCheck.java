package io.github.q7nm.sencentra;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.sencentra.app.privacy.PrivacyService;
import io.github.q7nm.sencentra.identity.*;
import io.github.q7nm.sencentra.messaging.MessagingService;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.routing.*;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.vault.*;
import io.github.q7nm.sencentra.storage.*;
import io.github.q7nm.sencentra.storage.directory.*;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import java.nio.file.*;
import java.util.*;

public final class PrivacyCheck {
        private static void check(boolean value, String message) {
                if (!value)
                        throw new AssertionError(message);
        }

        public static void main(String[] args) throws Exception {
                Path root = Files.createTempDirectory("sencentra-privacy-");
                char[] password = "privacy-password".toCharArray();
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
                        String local = identity.nodeId(), peer = sender.nodeId();
                        var database = new DatabaseManager(root.resolve("local/sencentra.db"));
                        database.initialize();
                        var settings = new SettingsStorage(database);
                        var contacts = new ContactStorage(database);
                        var privacy = new PrivacyService(local, settings, contacts);
                        var storage = new MessageStorage(database);
                        var stats = new NetworkStatistics();
                        var routing = new DataRoutingService(local, new PeerManager(new ConnectionManager(), local),
                                        new RoutingTable(local, stats), p -> {
                                        }, stats);
                        var receiver = new OfflineEncryptionService(identity, vault);
                        var encryptor = new OfflineEncryptionService(sender, senderVault);
                        var bundle = receiver.publicBundle();
                        try (var history = new HistoryEncryptionService(vault.deriveKey("history"))) {
                                var messaging = new MessagingService(identity, p -> Optional.empty(), routing,
                                                new PeerStorage(database), storage,
                                                new EncryptionService(), history, new MessageSignatureService(),
                                                new ObjectMapper());
                                messaging.setPrivacy(privacy);
                                check(privacy.incomingAllowed(peer) && privacy.readAllowed(peer)
                                                && privacy.typingAllowed(peer),
                                                "Default privacy");
                                messaging.configurePrivacy(new PrivacyService.Preferences(true, true, true));
                                String first = UUID.randomUUID().toString();
                                var envelope = encryptor.encrypt(first, local, System.currentTimeMillis(),
                                                new MessageContent("first", null).encode(), bundle);
                                try {
                                        messaging.importOfflineMessage(envelope, receiver);
                                        throw new AssertionError("Stranger imported");
                                } catch (SecurityException expected) {
                                }
                                check(storage.findMessageById(first).isEmpty(), "Rejected history stored");
                                contacts.add(peer, null);
                                messaging.importOfflineMessage(envelope, receiver);
                                check(storage.findMessageById(first).orElseThrow().unread(), "Contact import failed");
                                messaging.markRead(peer, List.of(first));
                                messaging.queuePendingReadReceipt();
                                var receipt = storage.pendingControls(local, peer).getFirst();
                                check(receipt.control() && receipt.status().equals("QUEUED"), "Read receipt missing");
                                messaging.configurePrivacy(new PrivacyService.Preferences(true, false, false));
                                check(storage.findMessageById(receipt.messageId()).orElseThrow().deleted(),
                                                "Queued read receipt retained");
                                check(!messaging.allowPendingSend(receipt), "Stale read receipt may send");
                                String second = UUID.randomUUID().toString();
                                var next = encryptor.encrypt(second, local, System.currentTimeMillis(),
                                                new MessageContent("second", null).encode(), bundle);
                                messaging.importOfflineMessage(next, receiver);
                                messaging.enqueueMessage(peer, "private reply", null, true);
                                check(!storage.findMessageById(second).orElseThrow().unread()
                                                && storage.findPendingRead(local).isEmpty(),
                                                "Private reply did not clear unread or queued a receipt");
                                messaging.blockPeer(peer, true);
                                String third = UUID.randomUUID().toString();
                                var blocked = encryptor.encrypt(third, local, System.currentTimeMillis(),
                                                new MessageContent("blocked", null).encode(), bundle);
                                try {
                                        messaging.importOfflineMessage(blocked, receiver);
                                        throw new AssertionError("Blocked message imported");
                                } catch (SecurityException expected) {
                                }
                                check(storage.findMessageById(third).isEmpty(), "Blocked history stored");
                                var restarted = new PrivacyService(local, settings, contacts);
                                check(restarted.isBlocked(peer) && !restarted.incomingAllowed(peer)
                                                && !restarted.typingAllowed(peer)
                                                && !restarted.readAllowed(peer), "Privacy not persisted");
                                messaging.blockPeer(peer, false);
                                messaging.configurePrivacy(new PrivacyService.Preferences(false, true, true));
                                check(storage.findPendingRead(local).isEmpty() && !messaging.allowPendingSend(receipt),
                                                "Disabled receipt revived");
                                messaging.importOfflineMessage(blocked, receiver);
                                check(storage.findMessageById(third).isPresent(), "Unblock failed");
                        }
                        System.out.println(
                                        "Sencentra persistent privacy, authenticated offline admission and read receipt suppression checks passed");
                } finally {
                        Arrays.fill(password, '\0');
                        try (var paths = Files.walk(root)) {
                                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(p);
                        }
                }
        }
}
