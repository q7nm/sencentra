package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.transfer.FileTransferService;
import io.github.q7nm.sencentra.identity.IdentityManager;
import io.github.q7nm.sencentra.identity.IdentityStorage;
import io.github.q7nm.sencentra.messaging.HistoryExport;
import io.github.q7nm.sencentra.messaging.MessagingService;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.ConnectionManager;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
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

@Tag("component")
@Tag("message-copy")
@Timeout(180)
final class MessageCopyTest {

    private static void expireQueuedText(DatabaseManager database, String messageId) throws SQLException {
        try (var connection = database.getConnection(); var statement = connection.prepareStatement("""
                UPDATE messages SET status = 'EXPIRED'
                WHERE message_id = ? AND status = 'QUEUED' AND control = 0 AND file_offer_record = 0
                """)) {
            statement.setString(1, messageId);
            assertTrue(statement.executeUpdate() == 1, "Expired text fixture not prepared");
        }
    }

    @Test
    void copiesMessagesWithoutReusingIdentity(@TempDir Path root) throws Exception {
        char[] password = "message-copy-password".toCharArray();
        try (var vault = new VaultManager(root.resolve("local/vault.bin"));
                var senderVault = new VaultManager(root.resolve("sender/vault.bin"))) {
            vault.create(password);
            senderVault.create(password);
            var identity = new IdentityManager(new IdentityStorage(vault, root.resolve("local/identity.bin")))
                    .createIdentity();
            var sender = new IdentityManager(new IdentityStorage(senderVault, root.resolve("sender/identity.bin")))
                    .createIdentity();
            String local = identity.nodeId(), peer = sender.nodeId(), other = "c".repeat(64);
            var db = new DatabaseManager(root.resolve("local/sencentra.db"));
            db.initialize();
            var storage = new MessageStorage(db);
            var contacts = new ContactStorage(db);
            var stats = new NetworkStatistics();
            var routing = new DataRoutingService(local, new PeerManager(new ConnectionManager(), local),
                    new RoutingTable(local, stats), p -> {
                    }, stats);
            var receiver = new OfflineEncryptionService(identity, vault);
            var encryptor = new OfflineEncryptionService(sender, senderVault);
            var bundle = receiver.publicBundle();
            try (var history = new HistoryEncryptionService(vault.deriveKey("history"));
                    var spool = FileSpool.open(db, local, vault)) {
                var messaging = new MessagingService(identity, p -> Optional.empty(), routing, new PeerStorage(db),
                        storage, new EncryptionService(), history, new MessageSignatureService(),
                        JsonDecoding.createMapper());
                String incoming = UUID.randomUUID().toString();
                messaging.importOfflineMessage(encryptor.encrypt(incoming, local, System.currentTimeMillis(),
                        new MessageContent("incoming original", null).encode(), bundle), receiver);
                String expired = messaging.enqueueMessage(peer, "retry original", null, false);
                expireQueuedText(db, expired);
                byte[] original = storage.findMessageById(expired).orElseThrow().localPayload();
                assertTrue(messaging.retryText(peer, expired).equals(expired), "Retry changed ID");
                var retried = storage.findMessageById(expired).orElseThrow();
                assertTrue(retried.status().equals("QUEUED") && Arrays.equals(original, retried.localPayload()),
                        "Retry payload");
                try {
                    messaging.retryText(peer, expired);
                    throw new AssertionError("Repeated retry accepted");
                } catch (IllegalArgumentException expected) {
                }
                String edited = messaging.enqueueMessage(peer, "old text", null, false);
                messaging.editMessage(peer, edited, "new text");
                expireQueuedText(db, edited);
                String replacement = messaging.retryText(peer, edited);
                assertTrue(
                        !replacement.equals(edited)
                                && messaging.messageForCopy(peer, replacement).text().equals("new text")
                                && storage.findMessageById(edited).orElseThrow().status().equals("EXPIRED"),
                        "Edited retry");
                String forwarded = messaging.forwardText(peer, edited, other);
                var copy = messaging.messageForCopy(other, forwarded);
                assertTrue(copy.forwarded() && copy.text().equals("new text") && copy.replyToMessageId() == null
                        && copy.sourceId().equals(local) && !forwarded.equals(edited), "Forward semantics");
                byte[] plain = history.decrypt(storage.findMessageById(forwarded).orElseThrow().localPayload(),
                        forwarded, local, other);
                assertTrue(MessageContent.decode(plain).forwarded(), "Forward wire flag");
                assertTrue(!FileControl.matches(plain), "Forward collides with file control");
                byte[] legacy = plain.clone();
                legacy[3] = 5;
                assertTrue(MessageContent.decode(legacy).forwarded(), "Legacy local forwarded history");
                MessageContent.normalizeStoredForward(legacy);
                assertTrue(Arrays.equals(legacy, plain), "Legacy queued forward normalization");
                Arrays.fill(legacy, (byte) 0);
                Arrays.fill(plain, (byte) 0);
                String fromPeer = messaging.forwardText(peer, incoming, other);
                assertTrue(messaging.messageForCopy(other, fromPeer).forwarded(), "Incoming forward");
                try {
                    messaging.forwardText(other, incoming, peer);
                    throw new AssertionError("Wrong conversation accepted");
                } catch (IllegalArgumentException expected) {
                }
                messaging.deleteMessage(peer, incoming, false);
                try {
                    messaging.forwardText(peer, incoming, other);
                    throw new AssertionError("Deleted original accepted");
                } catch (IllegalArgumentException expected) {
                }
                assertTrue(messaging.messageForCopy(other, fromPeer).text().equals("incoming original"),
                        "Forward depended on original");
                byte[] data = new byte[300000];
                new Random(12).nextBytes(data);
                var file = spool.prepareOutgoing(data, "image.png", peer, "image/png", FileWorkProgress.NONE);
                byte[] key = spool.copyFileKey(file.transferId());
                messaging.queueFileOffer(file, key, "caption", null, false,
                        FileAttachmentMetadata.Presentation.DOCUMENT);
                try (var transfers = new FileTransferService(local, spool, storage, contacts, messaging, () -> {
                })) {
                    var forwardedFile = transfers.copyAttachment(peer, file.transferId(), other, false,
                            FileWorkProgress.NONE);
                    assertTrue(!forwardedFile.transferId().equals(file.transferId())
                            && forwardedFile.sha256().equals(file.sha256())
                            && forwardedFile.destinationId().equals(other), "File manifest copy");
                    byte[] copiedKey = spool.copyFileKey(forwardedFile.transferId());
                    try {
                        assertTrue(!Arrays.equals(key, copiedKey), "File key reused");
                    } finally {
                        Arrays.fill(copiedKey, (byte) 0);
                    }
                    var copied = messaging.messageForCopy(other, forwardedFile.transferId());
                    assertTrue(copied.forwarded() && copied.text().equals("caption")
                            && copied.attachment().fileName().equals("image.png") && !copied.attachment().photo(),
                            "Forwarded attachment metadata");
                    var png = root.resolve("valid.png");
                    var raster = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
                    ImageIO.write(raster, "png", png.toFile());
                    raster.flush();
                    var photo = transfers.offerImage(peer, png, ImageCompression.Mode.COMPRESSED, "photo caption", null,
                            FileWorkProgress.NONE);
                    var document = transfers.offerImage(peer, png, ImageCompression.Mode.ORIGINAL, "document caption",
                            null, FileWorkProgress.NONE);
                    assertTrue(messaging.messageForCopy(peer, photo.transferId()).attachment().photo(),
                            "Photo presentation lost in history");
                    assertTrue(!messaging.messageForCopy(peer, document.transferId()).attachment().photo(),
                            "Original image is not document");
                    try (var offer = messaging.readFileOffer(photo.transferId())) {
                        assertTrue(offer.attachment().presentation() == FileAttachmentMetadata.Presentation.PHOTO,
                                "Photo wire metadata");
                        byte[] encoded = offer.encode();
                        try (var decoded = FileControl.decode(encoded)) {
                            assertTrue(decoded.attachment().equals(offer.attachment()), "Photo offer round trip");
                        } finally {
                            Arrays.fill(encoded, (byte) 0);
                        }
                    }
                    byte[] clipboard = Files.readAllBytes(png);
                    try {
                        var clipPhoto = transfers.offerClipboardImage(peer, clipboard, ImageCompression.Mode.COMPRESSED,
                                "clipboard photo", null, FileWorkProgress.NONE);
                        var clipFile = transfers.offerClipboardImage(peer, clipboard, ImageCompression.Mode.ORIGINAL,
                                "clipboard document", null, FileWorkProgress.NONE);
                        assertTrue(messaging.messageForCopy(peer, clipPhoto.transferId()).attachment().photo(),
                                "Clipboard photo mode");
                        assertTrue(!messaging.messageForCopy(peer, clipFile.transferId()).attachment().photo(),
                                "Clipboard document mode");
                        Path exportedClipboard = root.resolve("clipboard-export.png");
                        spool.export(clipFile.transferId(), exportedClipboard, FileWorkProgress.NONE);
                        assertTrue(Arrays.equals(clipboard, Files.readAllBytes(exportedClipboard)),
                                "Clipboard document bytes changed");
                        assertTrue(Arrays.equals(clipboard, Files.readAllBytes(png)), "Clipboard input mutated");
                        try {
                            transfers.offerClipboardImage(peer, new byte[] { 1, 2, 3 }, ImageCompression.Mode.ORIGINAL,
                                    "", null, FileWorkProgress.NONE);
                            throw new AssertionError("Invalid clipboard image accepted");
                        } catch (IllegalArgumentException expected) {
                        }
                    } finally {
                        Arrays.fill(clipboard, (byte) 0);
                    }
                    var photoCopy = transfers.copyAttachment(peer, photo.transferId(), other, false,
                            FileWorkProgress.NONE);
                    assertTrue(messaging.messageForCopy(other, photoCopy.transferId()).attachment().photo(),
                            "Forward photo presentation");
                    var photoBytes = transfers.previewImage(other, photoCopy.transferId(), 768);
                    assertTrue(photoBytes.length > 0, "Verified photo preview");
                    Arrays.fill(photoBytes, (byte) 0);
                    Path output = root.resolve("forwarded.png");
                    spool.export(forwardedFile.transferId(), output, FileWorkProgress.NONE);
                    assertTrue(Arrays.equals(data, Files.readAllBytes(output)), "Forwarded bytes changed");
                    assertTrue(spool.snapshot(file.transferId()).orElseThrow().exportedAt() == 0,
                            "Original marked exported");
                } finally {
                    Arrays.fill(key, (byte) 0);
                }
                Path exported = root.resolve("chat.json");
                messaging.exportHistory(other, exported, HistoryExport.Format.JSON, true);
                assertTrue(Files.readString(exported).contains("\"forwarded\":true"),
                        "Forward flag omitted from export");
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
