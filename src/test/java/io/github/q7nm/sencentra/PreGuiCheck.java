package io.github.q7nm.sencentra;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.metrics.TokenBucket;
import io.github.q7nm.sencentra.network.transport.StreamFrameCodec;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.offline.OfflineReceipt;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import io.github.q7nm.sencentra.storage.offline.OfflinePlacementStorage;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;
import io.github.q7nm.sencentra.storage.offline.OfflineKeyStorage;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;
import io.github.q7nm.sencentra.storage.SettingsStorage;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.*;

public final class PreGuiCheck {

        public static void main(String[] args) throws Exception {
                Path directory = Files.createTempDirectory("sencentra-audit-");
                try {
                        NodeIdentity sender = identity();
                        NodeIdentity recipient = identity();
                        NodeIdentity relay = identity();
                        NodeIdentity stranger = identity();
                        var database = new DatabaseManager(directory.resolve("test.db"));
                        database.initialize();
                        database.initialize();
                        var storage = new RelayStorage(database, new SettingsStorage(database));
                        var messages = new MessageStorage(database);
                        var placements = new OfflinePlacementStorage(database);
                        var peers = new PeerStorage(database);
                        var keys = new OfflineKeyStorage(database);
                        String messageId = UUID.randomUUID().toString();
                        var plain = new MessageContent("plain text", null);
                        reject(IllegalArgumentException.class,
                                        () -> MessageContent.decode("plain text".getBytes(StandardCharsets.UTF_8)));
                        check(plain.equals(MessageContent.decode(plain.encode())),
                                        "plain content round trip");
                        var reply = new MessageContent("Ответ 📨", messageId);
                        check(reply.equals(MessageContent.decode(reply.encode())),
                                        "reply content round trip");
                        reject(IllegalArgumentException.class, () -> reply.validateFor(messageId));
                        reject(IllegalArgumentException.class,
                                        () -> MessageContent.decode(new byte[] { (byte) 0xff }));
                        reject(IllegalArgumentException.class,
                                        () -> new MessageContent("text", "invalid"));
                        byte[] plaintext = "offline regression check".getBytes(StandardCharsets.UTF_8);

                        try (var senderVault = new VaultManager(directory.resolve("sender.vault"));
                                        var recipientVault = new VaultManager(directory.resolve("recipient.vault"))) {
                                senderVault.create("test-password-a".toCharArray());
                                recipientVault.create("test-password-b".toCharArray());
                                var encryptor = new OfflineEncryptionService(sender, senderVault);
                                var decryptor = new OfflineEncryptionService(recipient, recipientVault);
                                var bundle = decryptor.publicBundle();
                                check(!keys.remember(bundle), "unknown peer accepted into offline key cache");
                                peers.rememberAuthenticatedPeer(recipient.nodeId(), bundle.identityKey());
                                check(keys.remember(bundle), "verified key not stored");
                                check(!keys.remember(bundle), "duplicate key inserted");
                                var envelope = encryptor.encrypt(messageId, recipient.nodeId(),
                                                System.currentTimeMillis(), plaintext,
                                                keys.find(recipient.nodeId()).orElseThrow());
                                check(Arrays.equals(plaintext, decryptor.decrypt(envelope)), "HPKE round trip");
                                reject(GeneralSecurityException.class, () -> encryptor.decrypt(envelope));
                                byte[] damaged = envelope.ciphertext();
                                damaged[0] ^= 1;
                                var tampered = new OfflineEncryptionService.Envelope(envelope.messageId(),
                                                envelope.sourceId(), envelope.destinationId(), envelope.createdAt(),
                                                envelope.senderIdentityKey(), envelope.recipientKeyId(),
                                                envelope.encapsulation(),
                                                damaged, envelope.signature());
                                reject(GeneralSecurityException.class, () -> decryptor.decrypt(tampered));

                                recipientVault.changePassword("test-password-b".toCharArray(),
                                                "new-password-b".toCharArray());
                                recipientVault.lock();
                                recipientVault.unlock("new-password-b".toCharArray());
                                check(Arrays.equals(bundle.encryptionKey(), decryptor.publicBundle().encryptionKey()),
                                                "offline key changed after password change");
                                check(Arrays.equals(plaintext, decryptor.decrypt(envelope)), "HPKE after vault reopen");

                                byte[] historyKey = senderVault.deriveKey("history");
                                try (var history = new HistoryEncryptionService(historyKey)) {
                                        byte[] local = history.encrypt(plaintext, messageId, sender.nodeId(),
                                                        recipient.nodeId());
                                        check(!Arrays.equals(local, plaintext), "plaintext in local payload");
                                        check(Arrays.equals(plaintext, history.decrypt(local, messageId,
                                                        sender.nodeId(), recipient.nodeId())),
                                                        "local history round trip");
                                        messages.saveMessage(new Message(messageId, sender.nodeId(), recipient.nodeId(),
                                                        new byte[0], local, System.currentTimeMillis(), "QUEUED"));
                                } finally {
                                        Arrays.fill(historyKey, (byte) 0);
                                }
                        }

                        storage.setLimits(4000, 100);
                        check(storage.reserve(sender.nodeId(), recipient.nodeId(), RelayStorage.Kind.FILE,
                                        101, 60000).isEmpty(), "file quota bypass");
                        check(storage.reserve(sender.nodeId(), recipient.nodeId(), RelayStorage.Kind.MESSAGE,
                                        1001, 60000).isEmpty(), "owner quota bypass");
                        var reserved = storage.reserve(sender.nodeId(), recipient.nodeId(), RelayStorage.Kind.MESSAGE,
                                        100, 60000).orElseThrow();
                        check(!storage.commit(sender.nodeId(), reserved.id()), "empty upload committed");
                        check(!storage.append(stranger.nodeId(), reserved.id(), 0, new byte[100]),
                                        "foreign upload accepted");
                        check(storage.append(sender.nodeId(), reserved.id(), 0, new byte[100]), "upload refused");
                        check(!storage.append(sender.nodeId(), reserved.id(), 0, new byte[100]),
                                        "duplicate chunk accepted");
                        check(storage.commit(sender.nodeId(), reserved.id()), "complete upload not committed");
                        check(storage.readChunk(stranger.nodeId(), reserved.id(), 0).isEmpty(),
                                        "foreign download allowed");
                        check(storage.readChunk(recipient.nodeId(), reserved.id(), 0).orElseThrow().length == 100,
                                        "recipient download failed");

                        storage.setLimits(0, 0);
                        check(storage.capacity().allocated() == 100, "quota reduction evicted committed object");
                        check(storage.reserve(sender.nodeId(), recipient.nodeId(), RelayStorage.Kind.MESSAGE,
                                        1, 60000).isEmpty(), "reservation accepted with zero quota");

                        var receipt = OfflineReceipt.create(recipient, relay.nodeId(), reserved.id(),
                                        messageId, sender.nodeId());
                        receipt.verify();
                        reject(GeneralSecurityException.class,
                                        () -> storage.acceptReceipt(relay.nodeId(), stranger.nodeId(), receipt));
                        check(storage.capacity().allocated() == 100, "invalid receipt removed data");
                        var foreignReceipt = OfflineReceipt.create(stranger, relay.nodeId(), reserved.id(),
                                        messageId, sender.nodeId());
                        check(!storage.acceptReceipt(relay.nodeId(), stranger.nodeId(), foreignReceipt),
                                        "wrong recipient receipt accepted");
                        check(storage.acceptReceipt(relay.nodeId(), recipient.nodeId(), receipt),
                                        "valid receipt rejected");
                        check(storage.acceptReceipt(relay.nodeId(), recipient.nodeId(), receipt),
                                        "receipt not idempotent");
                        check(storage.capacity().allocated() == 0, "receipt did not release quota");
                        check(storage.readChunk(recipient.nodeId(), reserved.id(), 0).isEmpty(), "chunk not deleted");
                        check(storage.listReceipts(sender.nodeId(), null).size() == 1, "sender receipt missing");
                        check(storage.listReceipts(stranger.nodeId(), null).isEmpty(), "foreign receipt leaked");

                        long now = System.currentTimeMillis();
                        check(!messages.markOfflineDelivered(messageId, sender.nodeId(), recipient.nodeId(),
                                        relay.nodeId(), reserved.id()), "delivery accepted without a commit attempt");
                        check(placements.begin(messageId, sender.nodeId(), recipient.nodeId(), relay.nodeId(),
                                        reserved.id(), now, now + 60000), "placement not created");
                        check(!messages.markOfflineDelivered(messageId, sender.nodeId(), recipient.nodeId(),
                                        relay.nodeId(), reserved.id()), "delivery accepted before commit attempt");
                        check(placements.transition(messageId, reserved.id(), OfflinePlacementStorage.State.UPLOADING,
                                        OfflinePlacementStorage.State.COMMITTING, now + 60000),
                                        "commit history missing");
                        check(!messages.markOfflineDelivered(messageId, sender.nodeId(), recipient.nodeId(),
                                        stranger.nodeId(), reserved.id()), "delivery accepted from wrong relay");
                        check(placements.begin(messageId, sender.nodeId(), recipient.nodeId(), stranger.nodeId(),
                                        UUID.randomUUID().toString(), now + 60001, now + 120000),
                                        "expired placement not replaced");
                        check(messages.markOfflineDelivered(messageId, sender.nodeId(), recipient.nodeId(),
                                        relay.nodeId(), reserved.id()), "late receipt for previous placement rejected");
                        check("DELIVERED".equals(messages.findMessageById(messageId).orElseThrow().status()),
                                        "offline-only message not marked delivered");

                        var readContent = MessageContent.readReceipt(messageId);
                        check(readContent.equals(MessageContent.decode(readContent.encode())),
                                        "read receipt round trip");
                        check(readContent.encode().length == 20, "unexpected read receipt content length");
                        reject(IllegalArgumentException.class, () -> readContent.validateFor(messageId));
                        String incoming = UUID.randomUUID().toString();
                        messages.saveMessageIfAbsent(new Message(incoming, recipient.nodeId(), sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED"));
                        check(messages.markRead(sender.nodeId(), recipient.nodeId(), List.of(incoming)) == 1,
                                        "local read not marked");
                        check(messages.findPendingRead(sender.nodeId()).orElseThrow().messageId().equals(incoming),
                                        "pending receipt lost");
                        check(messages.markRead(sender.nodeId(), recipient.nodeId(), List.of(incoming)) == 0,
                                        "duplicate local read");
                        String controlId = UUID.randomUUID().toString();
                        var control = new Message(controlId, sender.nodeId(), recipient.nodeId(),
                                        new byte[0], new byte[] { 3 }, now, "QUEUED", false, true);
                        check(messages.queueReadReceipt(incoming, control), "receipt not queued");
                        check(!messages.queueReadReceipt(incoming, control), "duplicate receipt queued");
                        check(messages.findPendingRead(sender.nodeId()).isEmpty(), "pending receipt not cleared");
                        check(messages.findMessagesWithPeer(sender.nodeId(), recipient.nodeId(), 50, 0).stream()
                                        .noneMatch(nonnullValue -> Objects.requireNonNull(nonnullValue).control()),
                                        "control message visible in history");
                        var wrongReceipt = new Message(UUID.randomUUID().toString(), stranger.nodeId(), sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
                        messages.importReadReceipt(wrongReceipt, messageId);
                        check("DELIVERED".equals(messages.findMessageById(messageId).orElseThrow().status()),
                                        "foreign read receipt changed message");
                        var validReceipt = new Message(UUID.randomUUID().toString(), recipient.nodeId(),
                                        sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
                        check(messages.importReadReceipt(validReceipt, messageId), "read receipt not imported");
                        check(!messages.importReadReceipt(validReceipt, messageId), "duplicate receipt imported");
                        check("READ".equals(messages.findMessageById(messageId).orElseThrow().status()),
                                        "read status not updated");
                        check(!messages.markDelivered(messageId), "read status downgraded");

                        var editContent = MessageContent.edit(messageId, 2, "Исправлено 📨");
                        check(editContent.equals(MessageContent.decode(editContent.encode())),
                                        "edit content round trip");
                        reject(IllegalArgumentException.class, () -> editContent.validateFor(messageId));
                        reject(IllegalArgumentException.class,
                                        () -> MessageContent.edit(messageId, 0, "invalid"));
                        String pendingOriginal = UUID.randomUUID().toString();
                        messages.saveMessage(new Message(pendingOriginal, sender.nodeId(), recipient.nodeId(),
                                        new byte[0], new byte[] { 2 }, now + 1, "QUEUED"));
                        String pendingEdit = UUID.randomUUID().toString();
                        var editControl = new Message(pendingEdit, sender.nodeId(), recipient.nodeId(),
                                        new byte[0], new byte[] { 3 }, now + 2, "QUEUED", false, true);
                        check(!messages.queueEdit(incoming, 1, new byte[] { 9 }, editControl), "foreign edit queued");
                        check(messages.queueEdit(pendingOriginal, 1, new byte[] { 4 }, editControl), "edit not queued");
                        check(messages.findEditRevision(pendingOriginal) == 1, "local revision not saved");
                        check(!messages.queueEdit(pendingOriginal, 1, new byte[] { 9 }, editControl),
                                        "duplicate revision queued");
                        check(messages.reserveAttempt(controlId, now + 10, now + 60000),
                                        "cannot defer earlier control");
                        check(messages.reserveAttempt(pendingOriginal, now + 10, now + 60000), "cannot defer original");
                        check(messages.findNextPending(sender.nodeId(), now + 10).isEmpty(),
                                        "edit sent before original delivery");
                        messages.updateStatus(pendingOriginal, "DELIVERED");
                        check(messages.findNextPending(sender.nodeId(), now + 10).orElseThrow().messageId()
                                        .equals(pendingEdit),
                                        "edit not released after delivery");
                        var newerEdit = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
                        var olderEdit = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
                        check(messages.importEdit(newerEdit, incoming, 2, new byte[] { 8 }),
                                        "newer revision not imported");
                        check(messages.importEdit(olderEdit, incoming, 1, new byte[] { 7 }),
                                        "old revision not acknowledged");
                        check(messages.findEditRevision(incoming) == 2, "older revision overwrote newer edit");
                        check(Arrays.equals(messages.findEdit(incoming).orElseThrow().localPayload(), new byte[] { 8 }),
                                        "older payload overwrote latest edit");
                        check(!messages.importEdit(newerEdit, incoming, 2, new byte[] { 8 }),
                                        "duplicate edit imported");
                        var foreignEdit = new Message(UUID.randomUUID().toString(), stranger.nodeId(), sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
                        reject(SecurityException.class,
                                        () -> messages.importEdit(foreignEdit, incoming, 3, new byte[] { 9 }));
                        check(messages.findMessageById(foreignEdit.messageId()).isEmpty(),
                                        "foreign edit not rolled back");
                        check(messages.findMessagesWithPeer(sender.nodeId(), recipient.nodeId(), 50, 0).stream()
                                        .noneMatch(nonnullValue -> Objects.requireNonNull(nonnullValue).control()),
                                        "edit visible as separate message");

                        var deletionContent = MessageContent.delete(messageId);
                        check(deletionContent.equals(MessageContent.decode(deletionContent.encode())),
                                        "deletion content round trip");
                        reject(IllegalArgumentException.class, () -> deletionContent.validateFor(messageId));
                        var foreignDelete = new Message(UUID.randomUUID().toString(), stranger.nodeId(),
                                        sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
                        reject(SecurityException.class, () -> messages.importDeletion(foreignDelete, incoming));
                        check(messages.findMessageById(foreignDelete.messageId()).isEmpty(),
                                        "foreign deletion persisted");
                        var remoteDelete = new Message(UUID.randomUUID().toString(), recipient.nodeId(),
                                        sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
                        check(messages.importDeletion(remoteDelete, incoming), "deletion not imported");
                        check(!messages.importDeletion(remoteDelete, incoming), "duplicate deletion inserted");
                        var deletedMessage = messages.findMessageById(incoming).orElseThrow();
                        check(deletedMessage.deleted() && deletedMessage.localPayload() == null
                                        && deletedMessage.encryptedPayload().length == 0 && !deletedMessage.unread(),
                                        "deleted payload retained");
                        check(messages.findEdit(incoming).isEmpty(), "edit retained after deletion");
                        check(messages.findMessageById(newerEdit.messageId()).orElseThrow().deleted(),
                                        "edit control retained");
                        var lateEdit = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
                        check(messages.importEdit(lateEdit, incoming, 3, new byte[] { 9 }),
                                        "late edit not acknowledged");
                        check(messages.findEdit(incoming).isEmpty(), "late edit resurrected deleted message");
                        check(messages.findMessageById(lateEdit.messageId()).orElseThrow().deleted(),
                                        "late edit payload retained");
                        check(!messages.importVisibleMessage(new Message(incoming, recipient.nodeId(), sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED")),
                                        "duplicate resurrected deleted message");

                        String earlyId = UUID.randomUUID().toString();
                        var earlyDelete = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
                        check(messages.importDeletion(earlyDelete, earlyId), "early deletion rejected");
                        var earlyEdit = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
                        check(messages.importEdit(earlyEdit, earlyId, 1, new byte[] { 9 }),
                                        "early deleted edit not acknowledged");
                        check(!messages.importVisibleMessage(new Message(earlyId, recipient.nodeId(), sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED")),
                                        "late original displayed");
                        check(messages.findMessageById(earlyId).orElseThrow().deleted(),
                                        "early deletion marker missing");

                        String scopedId = UUID.randomUUID().toString();
                        var scopedDelete = new Message(UUID.randomUUID().toString(), stranger.nodeId(), sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
                        check(messages.importDeletion(scopedDelete, scopedId), "scoped deletion not recorded");
                        check(messages.importVisibleMessage(new Message(scopedId, recipient.nodeId(), sender.nodeId(),
                                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED")),
                                        "foreign early deletion suppressed message");
                        var localDeleteControl = new Message(UUID.randomUUID().toString(), sender.nodeId(),
                                        recipient.nodeId(),
                                        new byte[0], new byte[] { 3 }, now, "QUEUED", false, true);
                        check(!messages.deleteLocal(sender.nodeId(), recipient.nodeId(), scopedId, localDeleteControl),
                                        "receiver could revoke peer's message");
                        check(messages.deleteLocal(sender.nodeId(), recipient.nodeId(), scopedId, null),
                                        "local incoming deletion failed");
                        check(messages.deleteLocal(sender.nodeId(), recipient.nodeId(), pendingOriginal,
                                        localDeleteControl),
                                        "outgoing revocation failed");
                        check(messages.findMessageById(pendingEdit).orElseThrow().deleted(),
                                        "queued edit not canceled");
                        check(messages.findMessageById(localDeleteControl.messageId()).isPresent(),
                                        "deletion not queued");
                        check(!messages.markDelivered(pendingOriginal), "deleted status downgraded");
                        check(messages.findMessagesWithPeer(sender.nodeId(), recipient.nodeId(), 50, 0).stream()
                                        .noneMatch(nonnullValue -> Objects.requireNonNull(nonnullValue).deleted()),
                                        "deleted row visible in history");

                        var outdated = new DatabaseManager(directory.resolve("outdated.db"));
                        try (var connection = outdated.getConnection(); var statement = connection.createStatement()) {
                                statement.execute("CREATE TABLE old_messages(id TEXT)");
                                statement.execute("INSERT INTO old_messages VALUES ('preserve')");
                        }
                        reject(SQLException.class, outdated::initialize);
                        try (var connection = outdated.getConnection();
                                        var statement = connection.createStatement();
                                        var result = statement.executeQuery("SELECT id FROM old_messages")) {
                                check(result.next() && "preserve".equals(result.getString(1)), "old database modified");
                        }

                        var codec = new StreamFrameCodec(new NetworkStatistics());
                        var packet = new Packet(PacketType.PING, sender.nodeId(), relay.nodeId(), null,
                                        0, List.of(), 0, new ObjectMapper().createObjectNode());
                        var bytes = new ByteArrayOutputStream();
                        codec.write(bytes, packet);
                        check(packet.equals(codec.read(new ByteArrayInputStream(bytes.toByteArray()))),
                                        "frame round trip");
                        reject(IOException.class,
                                        () -> codec.read(new ByteArrayInputStream(new byte[] { 0, 0, 0, 0 })));
                        reject(IOException.class, () -> codec
                                        .read(new ByteArrayInputStream(new byte[] { 0, 0, 0, 4, 'n', 'u', 'l', 'l' })));
                        var mapper = new ObjectMapper();
                        byte[] json = "\"sencentra\"".getBytes(StandardCharsets.UTF_8);
                        check("sencentra".equals(JsonDecoding.read(mapper, json, String.class)),
                                        "JSON value round trip");
                        check("sencentra".equals(JsonDecoding.tree(mapper, mapper.readTree(json), String.class)),
                                        "JSON tree round trip");
                        reject(IOException.class, () -> JsonDecoding.read(mapper,
                                        "null".getBytes(StandardCharsets.UTF_8), String.class));
                        reject(IllegalArgumentException.class, () -> JsonDecoding.tree(mapper,
                                        mapper.getNodeFactory().nullNode(), String.class));
                        reject(IOException.class,
                                        () -> codec.read(new ByteArrayInputStream(bytes.toByteArray()), size -> false));
                        var bucket = new TokenBucket(4, 0.000001);
                        check(bucket.tryConsume(4) && !bucket.tryConsume(1), "rate limit bypass");
                        System.out.println("Sencentra component checks passed");
                } finally {
                        try (var paths = Files.walk(directory)) {
                                for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(path);
                        }
                }
        }

        private static NodeIdentity identity() throws Exception {
                var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                return new NodeIdentity(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                                .digest(pair.getPublic().getEncoded())), pair);
        }

        private static void check(boolean condition, String reason) {
                if (!condition)
                        throw new AssertionError(reason);
        }

        private static void reject(Class<? extends Exception> expected, CheckedAction action) throws Exception {
                try {
                        action.run();
                } catch (Exception exception) {
                        if (expected.isInstance(exception))
                                return;
                        throw exception;
                }
                throw new AssertionError("Expected " + expected.getSimpleName());
        }

        @FunctionalInterface
        private interface CheckedAction {
                void run() throws Exception;
        }
}
