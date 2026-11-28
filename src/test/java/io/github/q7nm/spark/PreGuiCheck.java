package io.github.q7nm.spark;

import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.messaging.Message;
import io.github.q7nm.spark.network.NetworkStatistics;
import io.github.q7nm.spark.network.TokenBucket;
import io.github.q7nm.spark.protocol.FrameCodec;
import io.github.q7nm.spark.protocol.Packet;
import io.github.q7nm.spark.protocol.PacketType;
import io.github.q7nm.spark.security.HistoryEncryptionService;
import io.github.q7nm.spark.security.OfflineEncryptionService;
import io.github.q7nm.spark.security.OfflineReceipt;
import io.github.q7nm.spark.security.VaultManager;
import io.github.q7nm.spark.storage.DatabaseManager;
import io.github.q7nm.spark.storage.MessageStorage;
import io.github.q7nm.spark.storage.OfflinePlacementStorage;
import io.github.q7nm.spark.storage.PeerStorage;
import io.github.q7nm.spark.storage.OfflineKeyStorage;
import io.github.q7nm.spark.storage.RelayStorage;
import io.github.q7nm.spark.storage.SettingsStorage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

public final class PreGuiCheck {

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("spark-audit-");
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
            var plain = new io.github.q7nm.spark.messaging.MessageContent("plain text", null);
            reject(IllegalArgumentException.class,
                    () -> io.github.q7nm.spark.messaging.MessageContent.decode("plain text".getBytes(StandardCharsets.UTF_8)));
            check(plain.equals(io.github.q7nm.spark.messaging.MessageContent.decode(plain.encode())),
                    "plain content round trip");
            var reply = new io.github.q7nm.spark.messaging.MessageContent("Ответ 📨", messageId);
            check(reply.equals(io.github.q7nm.spark.messaging.MessageContent.decode(reply.encode())),
                    "reply content round trip");
            reject(IllegalArgumentException.class, () -> reply.validateFor(messageId));
            reject(IllegalArgumentException.class,
                    () -> io.github.q7nm.spark.messaging.MessageContent.decode(new byte[]{(byte) 0xff}));
            reject(IllegalArgumentException.class,
                    () -> new io.github.q7nm.spark.messaging.MessageContent("text", "invalid"));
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
                        System.currentTimeMillis(), plaintext, keys.find(recipient.nodeId()).orElseThrow());
                check(Arrays.equals(plaintext, decryptor.decrypt(envelope)), "HPKE round trip");
                reject(GeneralSecurityException.class, () -> encryptor.decrypt(envelope));
                byte[] damaged = envelope.ciphertext();
                damaged[0] ^= 1;
                var tampered = new OfflineEncryptionService.Envelope(envelope.messageId(),
                        envelope.sourceId(), envelope.destinationId(), envelope.createdAt(),
                        envelope.senderIdentityKey(), envelope.recipientKeyId(), envelope.encapsulation(),
                        damaged, envelope.signature());
                reject(GeneralSecurityException.class, () -> decryptor.decrypt(tampered));

                recipientVault.changePassword("test-password-b".toCharArray(), "new-password-b".toCharArray());
                recipientVault.lock();
                recipientVault.unlock("new-password-b".toCharArray());
                check(Arrays.equals(bundle.encryptionKey(), decryptor.publicBundle().encryptionKey()),
                        "offline key changed after password change");
                check(Arrays.equals(plaintext, decryptor.decrypt(envelope)), "HPKE after vault reopen");

                byte[] historyKey = senderVault.deriveKey("history");
                try (var history = new HistoryEncryptionService(historyKey)) {
                    byte[] local = history.encrypt(plaintext, messageId, sender.nodeId(), recipient.nodeId());
                    check(!Arrays.equals(local, plaintext), "plaintext in local payload");
                    check(Arrays.equals(plaintext, history.decrypt(local, messageId,
                            sender.nodeId(), recipient.nodeId())), "local history round trip");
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
            check(!storage.append(stranger.nodeId(), reserved.id(), 0, new byte[100]), "foreign upload accepted");
            check(storage.append(sender.nodeId(), reserved.id(), 0, new byte[100]), "upload refused");
            check(!storage.append(sender.nodeId(), reserved.id(), 0, new byte[100]), "duplicate chunk accepted");
            check(storage.commit(sender.nodeId(), reserved.id()), "complete upload not committed");
            check(storage.readChunk(stranger.nodeId(), reserved.id(), 0).isEmpty(), "foreign download allowed");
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
            check(storage.acceptReceipt(relay.nodeId(), recipient.nodeId(), receipt), "valid receipt rejected");
            check(storage.acceptReceipt(relay.nodeId(), recipient.nodeId(), receipt), "receipt not idempotent");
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
                    OfflinePlacementStorage.State.COMMITTING, now + 60000), "commit history missing");
            check(!messages.markOfflineDelivered(messageId, sender.nodeId(), recipient.nodeId(),
                    stranger.nodeId(), reserved.id()), "delivery accepted from wrong relay");
            check(placements.begin(messageId, sender.nodeId(), recipient.nodeId(), stranger.nodeId(),
                    UUID.randomUUID().toString(), now + 60001, now + 120000), "expired placement not replaced");
            check(messages.markOfflineDelivered(messageId, sender.nodeId(), recipient.nodeId(),
                    relay.nodeId(), reserved.id()), "late receipt for previous placement rejected");
            check("DELIVERED".equals(messages.findMessageById(messageId).orElseThrow().status()),
                    "offline-only message not marked delivered");

            var readContent = io.github.q7nm.spark.messaging.MessageContent.readReceipt(messageId);
            check(readContent.equals(io.github.q7nm.spark.messaging.MessageContent.decode(readContent.encode())),
                    "read receipt round trip");
            check(readContent.encode().length == 20, "unexpected read receipt content length");
            reject(IllegalArgumentException.class, () -> readContent.validateFor(messageId));
            String incoming = UUID.randomUUID().toString();
            messages.saveMessageIfAbsent(new Message(incoming, recipient.nodeId(), sender.nodeId(),
                    new byte[]{1}, new byte[]{2}, now, "RECEIVED"));
            check(messages.markRead(sender.nodeId(), recipient.nodeId(), List.of(incoming)) == 1,
                    "local read not marked");
            check(messages.findPendingRead(sender.nodeId()).orElseThrow().messageId().equals(incoming),
                    "pending receipt lost");
            check(messages.markRead(sender.nodeId(), recipient.nodeId(), List.of(incoming)) == 0,
                    "duplicate local read");
            String controlId = UUID.randomUUID().toString();
            var control = new Message(controlId, sender.nodeId(), recipient.nodeId(),
                    new byte[0], new byte[]{3}, now, "QUEUED", false, true);
            check(messages.queueReadReceipt(incoming, control), "receipt not queued");
            check(!messages.queueReadReceipt(incoming, control), "duplicate receipt queued");
            check(messages.findPendingRead(sender.nodeId()).isEmpty(), "pending receipt not cleared");
            check(messages.findMessagesWithPeer(sender.nodeId(), recipient.nodeId(), 50, 0).stream()
                    .noneMatch(Message::control), "control message visible in history");
            var wrongReceipt = new Message(UUID.randomUUID().toString(), stranger.nodeId(), sender.nodeId(),
                    new byte[]{1}, new byte[]{2}, now, "RECEIVED", false, true);
            messages.importReadReceipt(wrongReceipt, messageId);
            check("DELIVERED".equals(messages.findMessageById(messageId).orElseThrow().status()),
                    "foreign read receipt changed message");
            var validReceipt = new Message(UUID.randomUUID().toString(), recipient.nodeId(), sender.nodeId(),
                    new byte[]{1}, new byte[]{2}, now, "RECEIVED", false, true);
            check(messages.importReadReceipt(validReceipt, messageId), "read receipt not imported");
            check(!messages.importReadReceipt(validReceipt, messageId), "duplicate receipt imported");
            check("READ".equals(messages.findMessageById(messageId).orElseThrow().status()),
                    "read status not updated");
            check(!messages.markDelivered(messageId), "read status downgraded");

            var codec = new FrameCodec(new NetworkStatistics());
            var packet = new Packet(PacketType.PING, sender.nodeId(), relay.nodeId(), null,
                    0, List.of(), 0, new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode());
            var bytes = new ByteArrayOutputStream();
            codec.write(bytes, packet);
            check(packet.equals(codec.read(new ByteArrayInputStream(bytes.toByteArray()))), "frame round trip");
            reject(IOException.class, () -> codec.read(new ByteArrayInputStream(new byte[]{0,0,0,0})));
            reject(IOException.class, () -> codec.read(new ByteArrayInputStream(bytes.toByteArray()), size -> false));
            var bucket = new TokenBucket(4, 0.000001);
            check(bucket.tryConsume(4) && !bucket.tryConsume(1), "rate limit bypass");
            System.out.println("SPARK component checks passed");
        } finally {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static NodeIdentity identity() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return new NodeIdentity(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(pair.getPublic().getEncoded())), pair);
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    private static void reject(Class<? extends Exception> expected, CheckedAction action) throws Exception {
        try {
            action.run();
        } catch (Exception exception) {
            if (expected.isInstance(exception)) return;
            throw exception;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }
}
