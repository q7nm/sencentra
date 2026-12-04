package io.github.q7nm.sencentra;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.awt.image.BufferedImage;

import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.transfer.FileTransferService;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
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
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;

public final class MessageCopyCheck {
        private static void check(boolean value, String message) {
                if (!value)
                        throw new AssertionError(message);
        }

        public static void main(String[] args) throws Exception {
                Path root = Files.createTempDirectory("sencentra-message-copy-");
                char[] password = "message-copy-password".toCharArray();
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
                                                new PeerStorage(db),
                                                storage,
                                                new EncryptionService(), history, new MessageSignatureService(),
                                                new ObjectMapper());
                                String incoming = UUID.randomUUID().toString();
                                messaging.importOfflineMessage(encryptor.encrypt(incoming, local,
                                                System.currentTimeMillis(),
                                                new MessageContent("incoming original", null).encode(), bundle),
                                                receiver);
                                String expired = messaging.enqueueMessage(peer, "retry original");
                                storage.updateStatus(expired, "EXPIRED");
                                byte[] original = storage.findMessageById(expired).orElseThrow().localPayload();
                                check(messaging.retryText(peer, expired).equals(expired), "Retry changed ID");
                                var retried = storage.findMessageById(expired).orElseThrow();
                                check(retried.status().equals("QUEUED")
                                                && Arrays.equals(original, retried.localPayload()),
                                                "Retry payload");
                                try {
                                        messaging.retryText(peer, expired);
                                        throw new AssertionError("Repeated retry accepted");
                                } catch (IllegalArgumentException expected) {
                                }
                                String edited = messaging.enqueueMessage(peer, "old text");
                                messaging.editMessage(peer, edited, "new text");
                                storage.updateStatus(edited, "EXPIRED");
                                String replacement = messaging.retryText(peer, edited);
                                check(!replacement.equals(edited)
                                                && messaging.messageForCopy(peer, replacement).text().equals("new text")
                                                && storage.findMessageById(edited).orElseThrow().status()
                                                                .equals("EXPIRED"),
                                                "Edited retry");
                                String forwarded = messaging.forwardText(peer, edited, other);
                                var copy = messaging.messageForCopy(other, forwarded);
                                check(copy.forwarded() && copy.text().equals("new text")
                                                && copy.replyToMessageId() == null
                                                && copy.sourceId().equals(local) && !forwarded.equals(edited),
                                                "Forward semantics");
                                byte[] plain = history.decrypt(
                                                storage.findMessageById(forwarded).orElseThrow().localPayload(),
                                                forwarded, local, other);
                                check(MessageContent.decode(plain).forwarded(), "Forward wire flag");
                                check(!FileControl.matches(plain), "Forward collides with file control");
                                byte[] legacy = plain.clone();
                                legacy[3] = 5;
                                check(MessageContent.decode(legacy).forwarded(), "Legacy local forwarded history");
                                MessageContent.normalizeStoredForward(legacy);
                                check(Arrays.equals(legacy, plain), "Legacy queued forward normalization");
                                Arrays.fill(legacy, (byte) 0);
                                Arrays.fill(plain, (byte) 0);
                                String fromPeer = messaging.forwardText(peer, incoming, other);
                                check(messaging.messageForCopy(other, fromPeer).forwarded(), "Incoming forward");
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
                                check(messaging.messageForCopy(other, fromPeer).text().equals("incoming original"),
                                                "Forward depended on original");
                                byte[] data = new byte[300000];
                                new Random(12).nextBytes(data);
                                var file = spool.prepareOutgoing(data, "image.png", peer, "image/png");
                                byte[] key = spool.copyFileKey(file.transferId());
                                messaging.queueFileOffer(file, key, "caption", null);
                                try (var transfers = new FileTransferService(local, spool, storage, contacts, messaging,
                                                () -> {
                                                })) {
                                        var forwardedFile = transfers.copyAttachment(peer, file.transferId(), other,
                                                        false,
                                                        FileWorkProgress.NONE);
                                        check(!forwardedFile.transferId().equals(file.transferId())
                                                        && forwardedFile.sha256().equals(file.sha256())
                                                        && forwardedFile.destinationId().equals(other),
                                                        "File manifest copy");
                                        byte[] copiedKey = spool.copyFileKey(forwardedFile.transferId());
                                        try {
                                                check(!Arrays.equals(key, copiedKey), "File key reused");
                                        } finally {
                                                Arrays.fill(copiedKey, (byte) 0);
                                        }
                                        var copied = messaging.messageForCopy(other, forwardedFile.transferId());
                                        check(copied.forwarded() && copied.text().equals("caption")
                                                        && copied.attachment().fileName().equals("image.png")
                                                        && !copied.attachment().photo(),
                                                        "Forwarded attachment metadata");
                                        var png = root.resolve("valid.png");
                                        var raster = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
                                        ImageIO.write(raster, "png", png.toFile());
                                        raster.flush();
                                        var photo = transfers.offerImage(peer, png, ImageCompression.Mode.COMPRESSED,
                                                        "photo caption",
                                                        null);
                                        var document = transfers.offerImage(peer, png, ImageCompression.Mode.ORIGINAL,
                                                        "document caption",
                                                        null);
                                        check(messaging.messageForCopy(peer, photo.transferId()).attachment().photo(),
                                                        "Photo presentation lost in history");
                                        check(!messaging.messageForCopy(peer, document.transferId()).attachment()
                                                        .photo(),
                                                        "Original image is not document");
                                        try (var offer = messaging.readFileOffer(photo.transferId())) {
                                                check(offer.attachment()
                                                                .presentation() == FileAttachmentMetadata.Presentation.PHOTO,
                                                                "Photo wire metadata");
                                                byte[] encoded = offer.encode();
                                                try (var decoded = FileControl.decode(encoded)) {
                                                        check(decoded.attachment().equals(offer.attachment()),
                                                                        "Photo offer round trip");
                                                } finally {
                                                        Arrays.fill(encoded, (byte) 0);
                                                }
                                        }
                                        byte[] clipboard = Files.readAllBytes(png);
                                        try {
                                                var clipPhoto = transfers.offerClipboardImage(peer, clipboard,
                                                                ImageCompression.Mode.COMPRESSED, "clipboard photo",
                                                                null, FileWorkProgress.NONE);
                                                var clipFile = transfers.offerClipboardImage(peer, clipboard,
                                                                ImageCompression.Mode.ORIGINAL, "clipboard document",
                                                                null, FileWorkProgress.NONE);
                                                check(messaging.messageForCopy(peer, clipPhoto.transferId())
                                                                .attachment().photo(),
                                                                "Clipboard photo mode");
                                                check(!messaging.messageForCopy(peer, clipFile.transferId())
                                                                .attachment().photo(),
                                                                "Clipboard document mode");
                                                Path exportedClipboard = root.resolve("clipboard-export.png");
                                                spool.export(clipFile.transferId(), exportedClipboard);
                                                check(Arrays.equals(clipboard, Files.readAllBytes(exportedClipboard)),
                                                                "Clipboard document bytes changed");
                                                check(Arrays.equals(clipboard, Files.readAllBytes(png)),
                                                                "Clipboard input mutated");
                                                try {
                                                        transfers.offerClipboardImage(peer, new byte[] { 1, 2, 3 },
                                                                        ImageCompression.Mode.ORIGINAL, "", null,
                                                                        FileWorkProgress.NONE);
                                                        throw new AssertionError("Invalid clipboard image accepted");
                                                } catch (IllegalArgumentException expected) {
                                                }
                                        } finally {
                                                Arrays.fill(clipboard, (byte) 0);
                                        }
                                        var photoCopy = transfers.copyAttachment(peer, photo.transferId(), other, false,
                                                        FileWorkProgress.NONE);
                                        check(messaging.messageForCopy(other, photoCopy.transferId()).attachment()
                                                        .photo(),
                                                        "Forward photo presentation");
                                        var photoBytes = transfers.previewImage(other, photoCopy.transferId());
                                        check(photoBytes.length > 0, "Verified photo preview");
                                        Arrays.fill(photoBytes, (byte) 0);
                                        Path output = root.resolve("forwarded.png");
                                        spool.export(forwardedFile.transferId(), output);
                                        check(Arrays.equals(data, Files.readAllBytes(output)),
                                                        "Forwarded bytes changed");
                                        check(spool.snapshot(file.transferId()).orElseThrow().exportedAt() == 0,
                                                        "Original marked exported");
                                } finally {
                                        Arrays.fill(key, (byte) 0);
                                }
                                Path exported = root.resolve("chat.json");
                                messaging.exportHistory(other, exported, HistoryExport.Format.JSON, true);
                                check(Files.readString(exported).contains("\"forwarded\":true"),
                                                "Forward flag omitted from export");
                        }
                        System.out.println(
                                        "Sencentra expired text retry and independently encrypted message and file forwarding checks passed");
                } finally {
                        Arrays.fill(password, '\0');
                        try (var paths = Files.walk(root)) {
                                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(p);
                        }
                }
        }
}
