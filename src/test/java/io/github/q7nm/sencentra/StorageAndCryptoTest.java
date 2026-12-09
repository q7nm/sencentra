package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.metrics.TokenBucket;
import io.github.q7nm.sencentra.network.transport.StreamFrameCodec;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.offline.OfflineReceipt;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import io.github.q7nm.sencentra.storage.offline.OfflineKeyStorage;
import io.github.q7nm.sencentra.storage.offline.OfflinePlacementStorage;
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

@Tag("component")
@Tag("core")
@Timeout(180)
final class StorageAndCryptoTest {

    @Test
    void validatesContentAndReplyPayloads() throws CharacterCodingException {
        String messageId = UUID.randomUUID().toString();
        var plain = new MessageContent("plain text", null);
        assertThrows(IllegalArgumentException.class,
                () -> MessageContent.decode("plain text".getBytes(StandardCharsets.UTF_8)));
        assertTrue(plain.equals(MessageContent.decode(plain.encode())), "plain content round trip");
        var reply = new MessageContent("Ответ 📨", messageId);
        assertTrue(reply.equals(MessageContent.decode(reply.encode())), "reply content round trip");
        assertThrows(IllegalArgumentException.class, () -> reply.validateFor(messageId));
        assertThrows(IllegalArgumentException.class, () -> MessageContent.decode(new byte[] { (byte) 0xff }));
        assertThrows(IllegalArgumentException.class, () -> new MessageContent("text", "invalid"));
    }

    @Test
    void encryptsOfflineAndLocalHistoryAcrossVaultPasswordChange(@TempDir Path directory) throws Exception {
        NodeIdentity sender = identity(), recipient = identity();
        var database = new DatabaseManager(directory.resolve("test.db"));
        database.initialize();
        database.initialize();
        var messages = new MessageStorage(database);
        var peers = new PeerStorage(database);
        var keys = new OfflineKeyStorage(database);
        String messageId = UUID.randomUUID().toString();
        byte[] plaintext = "offline regression check".getBytes(StandardCharsets.UTF_8);

        try (var senderVault = new VaultManager(directory.resolve("sender.vault"));
                var recipientVault = new VaultManager(directory.resolve("recipient.vault"))) {
            senderVault.create("test-password-a".toCharArray());
            recipientVault.create("test-password-b".toCharArray());
            var encryptor = new OfflineEncryptionService(sender, senderVault);
            var decryptor = new OfflineEncryptionService(recipient, recipientVault);
            var bundle = decryptor.publicBundle();
            assertTrue(!keys.remember(bundle), "unknown peer accepted into offline key cache");
            peers.rememberAuthenticatedPeer(recipient.nodeId(), bundle.identityKey());
            assertTrue(keys.remember(bundle), "verified key not stored");
            assertTrue(!keys.remember(bundle), "duplicate key inserted");
            var envelope = encryptor.encrypt(messageId, recipient.nodeId(), System.currentTimeMillis(), plaintext,
                    keys.find(recipient.nodeId()).orElseThrow());
            assertTrue(Arrays.equals(plaintext, decryptor.decrypt(envelope)), "HPKE round trip");
            assertThrows(GeneralSecurityException.class, () -> encryptor.decrypt(envelope));
            byte[] damaged = envelope.ciphertext();
            damaged[0] ^= 1;
            var tampered = new OfflineEncryptionService.Envelope(envelope.messageId(), envelope.sourceId(),
                    envelope.destinationId(), envelope.createdAt(), envelope.senderIdentityKey(),
                    envelope.recipientKeyId(), envelope.encapsulation(), damaged, envelope.signature());
            assertThrows(GeneralSecurityException.class, () -> decryptor.decrypt(tampered));

            recipientVault.changePassword("test-password-b".toCharArray(), "new-password-b".toCharArray());
            recipientVault.lock();
            recipientVault.unlock("new-password-b".toCharArray());
            assertTrue(Arrays.equals(bundle.encryptionKey(), decryptor.publicBundle().encryptionKey()),
                    "offline key changed after password change");
            assertTrue(Arrays.equals(plaintext, decryptor.decrypt(envelope)), "HPKE after vault reopen");

            byte[] historyKey = senderVault.deriveKey("history");
            try (var history = new HistoryEncryptionService(historyKey)) {
                byte[] local = history.encrypt(plaintext, messageId, sender.nodeId(), recipient.nodeId());
                assertTrue(!Arrays.equals(local, plaintext), "plaintext in local payload");
                assertTrue(
                        Arrays.equals(plaintext,
                                history.decrypt(local, messageId, sender.nodeId(), recipient.nodeId())),
                        "local history round trip");
                messages.saveMessage(new Message(messageId, sender.nodeId(), recipient.nodeId(), new byte[0], local,
                        System.currentTimeMillis(), "QUEUED"));
            } finally {
                Arrays.fill(historyKey, (byte) 0);
            }
        }
        assertTrue(messages.findMessageById(messageId).isPresent());
    }

    @Test
    void enforcesRelayQuotaAndOnlyAcceptsRecipientReceipts(@TempDir Path directory) throws Exception {
        NodeIdentity sender = identity(), recipient = identity(), relay = identity(), stranger = identity();
        var database = new DatabaseManager(directory.resolve("test.db"));
        database.initialize();
        var storage = new RelayStorage(database, new SettingsStorage(database));
        String messageId = UUID.randomUUID().toString();
        storage.setLimits(4000, 100);
        assertTrue(storage.reserve(sender.nodeId(), recipient.nodeId(), RelayStorage.Kind.FILE, 101, 60000,
                UUID.randomUUID().toString()).isEmpty(), "file quota bypass");
        assertTrue(storage.reserve(sender.nodeId(), recipient.nodeId(), RelayStorage.Kind.MESSAGE, 1001, 60000,
                UUID.randomUUID().toString()).isEmpty(), "owner quota bypass");
        var reserved = storage.reserve(sender.nodeId(), recipient.nodeId(), RelayStorage.Kind.MESSAGE, 100, 60000,
                UUID.randomUUID().toString()).orElseThrow();
        assertTrue(!storage.commit(sender.nodeId(), reserved.id(), relay.nodeId()), "empty upload committed");
        assertTrue(!storage.append(stranger.nodeId(), reserved.id(), 0, new byte[100]), "foreign upload accepted");
        assertTrue(storage.append(sender.nodeId(), reserved.id(), 0, new byte[100]), "upload refused");
        assertTrue(!storage.append(sender.nodeId(), reserved.id(), 0, new byte[100]), "duplicate chunk accepted");
        assertTrue(storage.commit(sender.nodeId(), reserved.id(), relay.nodeId()), "complete upload not committed");
        assertTrue(storage.readChunk(stranger.nodeId(), reserved.id(), 0).isEmpty(), "foreign download allowed");
        assertTrue(storage.readChunk(recipient.nodeId(), reserved.id(), 0).orElseThrow().length == 100,
                "recipient download failed");

        storage.setLimits(0, 0);
        assertTrue(storage.capacity().allocated() == 100, "quota reduction evicted committed object");
        assertTrue(storage.reserve(sender.nodeId(), recipient.nodeId(), RelayStorage.Kind.MESSAGE, 1, 60000,
                UUID.randomUUID().toString()).isEmpty(), "reservation accepted with zero quota");

        var receipt = OfflineReceipt.create(recipient, relay.nodeId(), reserved.id(), messageId, sender.nodeId());
        receipt.verify();
        assertThrows(GeneralSecurityException.class,
                () -> storage.acceptReceipt(relay.nodeId(), stranger.nodeId(), receipt));
        assertTrue(storage.capacity().allocated() == 100, "invalid receipt removed data");
        var foreignReceipt = OfflineReceipt.create(stranger, relay.nodeId(), reserved.id(), messageId, sender.nodeId());
        assertTrue(!storage.acceptReceipt(relay.nodeId(), stranger.nodeId(), foreignReceipt),
                "wrong recipient receipt accepted");
        assertTrue(storage.acceptReceipt(relay.nodeId(), recipient.nodeId(), receipt), "valid receipt rejected");
        assertTrue(storage.acceptReceipt(relay.nodeId(), recipient.nodeId(), receipt), "receipt not idempotent");
        assertTrue(storage.capacity().allocated() == 0, "receipt did not release quota");
        assertTrue(storage.readChunk(recipient.nodeId(), reserved.id(), 0).isEmpty(), "chunk not deleted");
        assertTrue(storage.listReceipts(sender.nodeId(), null).size() == 1, "sender receipt missing");
        assertTrue(storage.listReceipts(stranger.nodeId(), null).isEmpty(), "foreign receipt leaked");
    }

    @Test
    void commitsLateReceiptsAndProtectsReadEditAndDeletionOrdering(@TempDir Path directory) throws Exception {
        NodeIdentity sender = identity(), recipient = identity(), relay = identity(), stranger = identity();
        var database = new DatabaseManager(directory.resolve("test.db"));
        database.initialize();
        var messages = new MessageStorage(database);
        var placements = new OfflinePlacementStorage(database);
        String messageId = UUID.randomUUID().toString();
        String reservation = UUID.randomUUID().toString();
        messages.saveMessage(new Message(messageId, sender.nodeId(), recipient.nodeId(), new byte[0], new byte[] { 1 },
                System.currentTimeMillis(), "QUEUED"));
        long now = System.currentTimeMillis();
        assertTrue(!messages.markOfflineDelivered(messageId, sender.nodeId(), recipient.nodeId(), relay.nodeId(),
                reservation), "delivery accepted without a commit attempt");
        assertTrue(placements.begin(messageId, sender.nodeId(), recipient.nodeId(), relay.nodeId(), reservation, now,
                now + 60000), "placement not created");
        assertTrue(!messages.markOfflineDelivered(messageId, sender.nodeId(), recipient.nodeId(), relay.nodeId(),
                reservation), "delivery accepted before commit attempt");
        assertTrue(placements.transition(messageId, reservation, OfflinePlacementStorage.State.UPLOADING,
                OfflinePlacementStorage.State.COMMITTING, now + 60000), "commit history missing");
        assertTrue(!messages.markOfflineDelivered(messageId, sender.nodeId(), recipient.nodeId(), stranger.nodeId(),
                reservation), "delivery accepted from wrong relay");
        assertTrue(placements.begin(messageId, sender.nodeId(), recipient.nodeId(), stranger.nodeId(),
                UUID.randomUUID().toString(), now + 60001, now + 120000), "expired placement not replaced");
        assertTrue(messages.markOfflineDelivered(messageId, sender.nodeId(), recipient.nodeId(), relay.nodeId(),
                reservation), "late receipt for previous placement rejected");
        assertTrue("DELIVERED".equals(messages.findMessageById(messageId).orElseThrow().status()),
                "offline-only message not marked delivered");

        var readContent = MessageContent.readReceipt(messageId);
        assertTrue(readContent.equals(MessageContent.decode(readContent.encode())), "read receipt round trip");
        assertTrue(readContent.encode().length == 20, "unexpected read receipt content length");
        assertThrows(IllegalArgumentException.class, () -> readContent.validateFor(messageId));
        String incoming = UUID.randomUUID().toString();
        assertTrue(messages.importVisibleMessage(new Message(incoming, recipient.nodeId(), sender.nodeId(),
                new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED")), "incoming fixture not imported");
        assertTrue(messages.markRead(sender.nodeId(), recipient.nodeId(), List.of(incoming), true) == 1,
                "local read not marked");
        assertTrue(messages.findPendingRead(sender.nodeId()).orElseThrow().messageId().equals(incoming),
                "pending receipt lost");
        assertTrue(messages.markRead(sender.nodeId(), recipient.nodeId(), List.of(incoming), true) == 0,
                "duplicate local read");
        String controlId = UUID.randomUUID().toString();
        var control = new Message(controlId, sender.nodeId(), recipient.nodeId(), new byte[0], new byte[] { 3 }, now,
                "QUEUED", false, true);
        assertTrue(messages.queueReadReceipt(incoming, control), "receipt not queued");
        assertTrue(!messages.queueReadReceipt(incoming, control), "duplicate receipt queued");
        assertTrue(messages.findPendingRead(sender.nodeId()).isEmpty(), "pending receipt not cleared");
        assertTrue(
                messages.findHistoryRows(sender.nodeId(), recipient.nodeId(), 50, 0).stream()
                        .noneMatch(nonnullValue -> Objects.requireNonNull(nonnullValue).message().control()),
                "control message visible in history");
        var wrongReceipt = new Message(UUID.randomUUID().toString(), stranger.nodeId(), sender.nodeId(),
                new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
        messages.importReadReceipt(wrongReceipt, messageId);
        assertTrue("DELIVERED".equals(messages.findMessageById(messageId).orElseThrow().status()),
                "foreign read receipt changed message");
        var validReceipt = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(),
                new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
        assertTrue(messages.importReadReceipt(validReceipt, messageId), "read receipt not imported");
        assertTrue(!messages.importReadReceipt(validReceipt, messageId), "duplicate receipt imported");
        assertTrue("READ".equals(messages.findMessageById(messageId).orElseThrow().status()),
                "read status not updated");
        assertTrue(!messages.markDelivered(messageId), "read status downgraded");

        var editContent = MessageContent.edit(messageId, 2, "Исправлено 📨");
        assertTrue(editContent.equals(MessageContent.decode(editContent.encode())), "edit content round trip");
        assertThrows(IllegalArgumentException.class, () -> editContent.validateFor(messageId));
        assertThrows(IllegalArgumentException.class, () -> MessageContent.edit(messageId, 0, "invalid"));
        String pendingOriginal = UUID.randomUUID().toString();
        messages.saveMessage(new Message(pendingOriginal, sender.nodeId(), recipient.nodeId(), new byte[0],
                new byte[] { 2 }, now + 1, "QUEUED"));
        String pendingEdit = UUID.randomUUID().toString();
        var editControl = new Message(pendingEdit, sender.nodeId(), recipient.nodeId(), new byte[0], new byte[] { 3 },
                now + 2, "QUEUED", false, true);
        assertTrue(!messages.queueEdit(incoming, 1, new byte[] { 9 }, editControl), "foreign edit queued");
        assertTrue(messages.queueEdit(pendingOriginal, 1, new byte[] { 4 }, editControl), "edit not queued");
        assertTrue(messages.findEditRevision(pendingOriginal) == 1, "local revision not saved");
        assertTrue(!messages.queueEdit(pendingOriginal, 1, new byte[] { 9 }, editControl), "duplicate revision queued");
        assertTrue(messages.reserveAttempt(controlId, now + 10, now + 60000), "cannot defer earlier control");
        assertTrue(messages.reserveAttempt(pendingOriginal, now + 10, now + 60000), "cannot defer original");
        assertTrue(messages.findNextPending(sender.nodeId(), now + 10, Set.of()).isEmpty(),
                "edit sent before original delivery");
        assertTrue(messages.recordTransmission(pendingOriginal, new byte[] { 1 }, now + 60000),
                "original transmission not recorded");
        assertTrue(messages.markDelivered(pendingOriginal), "original delivery not recorded");
        assertTrue(messages.findNextPending(sender.nodeId(), now + 10, Set.of()).orElseThrow().messageId()
                .equals(pendingEdit), "edit not released after delivery");
        var newerEdit = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(), new byte[] { 1 },
                new byte[] { 2 }, now, "RECEIVED", false, true);
        var olderEdit = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(), new byte[] { 1 },
                new byte[] { 2 }, now, "RECEIVED", false, true);
        assertTrue(messages.importEdit(newerEdit, incoming, 2, new byte[] { 8 }), "newer revision not imported");
        assertTrue(messages.importEdit(olderEdit, incoming, 1, new byte[] { 7 }), "old revision not acknowledged");
        assertTrue(messages.findEditRevision(incoming) == 2, "older revision overwrote newer edit");
        assertTrue(Arrays.equals(messages.findEdit(incoming).orElseThrow().localPayload(), new byte[] { 8 }),
                "older payload overwrote latest edit");
        assertTrue(!messages.importEdit(newerEdit, incoming, 2, new byte[] { 8 }), "duplicate edit imported");
        var foreignEdit = new Message(UUID.randomUUID().toString(), stranger.nodeId(), sender.nodeId(),
                new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
        assertThrows(SecurityException.class, () -> messages.importEdit(foreignEdit, incoming, 3, new byte[] { 9 }));
        assertTrue(messages.findMessageById(foreignEdit.messageId()).isEmpty(), "foreign edit not rolled back");
        assertTrue(
                messages.findHistoryRows(sender.nodeId(), recipient.nodeId(), 50, 0).stream()
                        .noneMatch(nonnullValue -> Objects.requireNonNull(nonnullValue).message().control()),
                "edit visible as separate message");

        var deletionContent = MessageContent.delete(messageId);
        assertTrue(deletionContent.equals(MessageContent.decode(deletionContent.encode())),
                "deletion content round trip");
        assertThrows(IllegalArgumentException.class, () -> deletionContent.validateFor(messageId));
        var foreignDelete = new Message(UUID.randomUUID().toString(), stranger.nodeId(), sender.nodeId(),
                new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
        assertThrows(SecurityException.class, () -> messages.importDeletion(foreignDelete, incoming));
        assertTrue(messages.findMessageById(foreignDelete.messageId()).isEmpty(), "foreign deletion persisted");
        var remoteDelete = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(),
                new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
        assertTrue(messages.importDeletion(remoteDelete, incoming), "deletion not imported");
        assertTrue(!messages.importDeletion(remoteDelete, incoming), "duplicate deletion inserted");
        var deletedMessage = messages.findMessageById(incoming).orElseThrow();
        assertTrue(
                deletedMessage.deleted() && deletedMessage.localPayload() == null
                        && deletedMessage.encryptedPayload().length == 0 && !deletedMessage.unread(),
                "deleted payload retained");
        assertTrue(messages.findEdit(incoming).isEmpty(), "edit retained after deletion");
        assertTrue(messages.findMessageById(newerEdit.messageId()).orElseThrow().deleted(), "edit control retained");
        var lateEdit = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(), new byte[] { 1 },
                new byte[] { 2 }, now, "RECEIVED", false, true);
        assertTrue(messages.importEdit(lateEdit, incoming, 3, new byte[] { 9 }), "late edit not acknowledged");
        assertTrue(messages.findEdit(incoming).isEmpty(), "late edit resurrected deleted message");
        assertTrue(messages.findMessageById(lateEdit.messageId()).orElseThrow().deleted(),
                "late edit payload retained");
        assertTrue(!messages.importVisibleMessage(new Message(incoming, recipient.nodeId(), sender.nodeId(),
                new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED")), "duplicate resurrected deleted message");

        String earlyId = UUID.randomUUID().toString();
        var earlyDelete = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(),
                new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
        assertTrue(messages.importDeletion(earlyDelete, earlyId), "early deletion rejected");
        var earlyEdit = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(), new byte[] { 1 },
                new byte[] { 2 }, now, "RECEIVED", false, true);
        assertTrue(messages.importEdit(earlyEdit, earlyId, 1, new byte[] { 9 }), "early deleted edit not acknowledged");
        assertTrue(!messages.importVisibleMessage(new Message(earlyId, recipient.nodeId(), sender.nodeId(),
                new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED")), "late original displayed");
        assertTrue(messages.findMessageById(earlyId).orElseThrow().deleted(), "early deletion marker missing");

        String scopedId = UUID.randomUUID().toString();
        var scopedDelete = new Message(UUID.randomUUID().toString(), stranger.nodeId(), sender.nodeId(),
                new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED", false, true);
        assertTrue(messages.importDeletion(scopedDelete, scopedId), "scoped deletion not recorded");
        assertTrue(
                messages.importVisibleMessage(new Message(scopedId, recipient.nodeId(), sender.nodeId(),
                        new byte[] { 1 }, new byte[] { 2 }, now, "RECEIVED")),
                "foreign early deletion suppressed message");
        var localDeleteControl = new Message(UUID.randomUUID().toString(), sender.nodeId(), recipient.nodeId(),
                new byte[0], new byte[] { 3 }, now, "QUEUED", false, true);
        assertTrue(!messages.deleteLocal(sender.nodeId(), recipient.nodeId(), scopedId, localDeleteControl),
                "receiver could revoke peer's message");
        assertTrue(messages.deleteLocal(sender.nodeId(), recipient.nodeId(), scopedId, null),
                "local incoming deletion failed");
        assertTrue(messages.deleteLocal(sender.nodeId(), recipient.nodeId(), pendingOriginal, localDeleteControl),
                "outgoing revocation failed");
        assertTrue(messages.findMessageById(pendingEdit).orElseThrow().deleted(), "queued edit not canceled");
        assertTrue(messages.findMessageById(localDeleteControl.messageId()).isPresent(), "deletion not queued");
        assertTrue(!messages.markDelivered(pendingOriginal), "deleted status downgraded");
        assertTrue(
                messages.findHistoryRows(sender.nodeId(), recipient.nodeId(), 50, 0).stream()
                        .noneMatch(nonnullValue -> Objects.requireNonNull(nonnullValue).message().deleted()),
                "deleted row visible in history");
    }

    @Test
    void rejectsLegacySchemaWithoutChangingTheDatabase(@TempDir Path directory) throws Exception {
        var outdated = new DatabaseManager(directory.resolve("outdated.db"));
        try (var connection = outdated.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE old_messages(id TEXT)");
            statement.execute("INSERT INTO old_messages VALUES ('preserve')");
        }
        assertThrows(SQLException.class, outdated::initialize);
        try (var connection = outdated.getConnection();
                var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT id FROM old_messages")) {
            assertTrue(result.next() && "preserve".equals(result.getString(1)), "old database modified");
        }
    }

    @Test
    void roundTripsFrameAndRejectsBadLengthNullAndAdmissionFailure() throws Exception {
        NodeIdentity sender = identity(), relay = identity();
        var codec = new StreamFrameCodec(new NetworkStatistics());
        var packet = new Packet(PacketType.PING, sender.nodeId(), relay.nodeId(), null, 0, List.of(), 0,
                JsonDecoding.createMapper().createObjectNode());
        var bytes = new ByteArrayOutputStream();
        codec.write(bytes, packet);
        assertTrue(packet.equals(codec.read(new ByteArrayInputStream(bytes.toByteArray()))), "frame round trip");
        assertThrows(IOException.class, () -> codec.read(new ByteArrayInputStream(new byte[] { 0, 0, 0, 0 })));
        assertThrows(IOException.class,
                () -> codec.read(new ByteArrayInputStream(new byte[] { 0, 0, 0, 4, 'n', 'u', 'l', 'l' })));
        var mapper = JsonDecoding.createMapper();
        byte[] json = "\"sencentra\"".getBytes(StandardCharsets.UTF_8);
        assertTrue("sencentra".equals(JsonDecoding.read(mapper, json, String.class)), "JSON value round trip");
        assertTrue("sencentra".equals(JsonDecoding.tree(mapper, mapper.readTree(json), String.class)),
                "JSON tree round trip");
        assertThrows(IOException.class,
                () -> JsonDecoding.read(mapper, "null".getBytes(StandardCharsets.UTF_8), String.class));
        assertThrows(IllegalArgumentException.class,
                () -> JsonDecoding.tree(mapper, mapper.getNodeFactory().nullNode(), String.class));
        assertThrows(IOException.class, () -> codec.read(new ByteArrayInputStream(bytes.toByteArray()), size -> false));
    }

    @Test
    void rateLimiterRejectsWorkBeyondItsCapacity() {
        var bucket = new TokenBucket(4, 0.000001);
        assertTrue(bucket.tryConsume(4) && !bucket.tryConsume(1), "rate limit bypass");
    }

    private static NodeIdentity identity() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return new NodeIdentity(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pair.getPublic().getEncoded())),
                pair);
    }
}
