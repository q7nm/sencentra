package io.github.q7nm.sencentra.app;

import static io.github.q7nm.sencentra.app.FileTransferFixture.CHUNK;
import static io.github.q7nm.sencentra.app.FileTransferFixture.accept;
import static io.github.q7nm.sencentra.app.FileTransferFixture.assertDeleted;
import static io.github.q7nm.sencentra.app.FileTransferFixture.assertNoRelaySpool;
import static io.github.q7nm.sencentra.app.FileTransferFixture.assertRelayOnly;
import static io.github.q7nm.sencentra.app.FileTransferFixture.attachment;
import static io.github.q7nm.sencentra.app.FileTransferFixture.bytes;
import static io.github.q7nm.sencentra.app.FileTransferFixture.chunks;
import static io.github.q7nm.sencentra.app.FileTransferFixture.complete;
import static io.github.q7nm.sencentra.app.FileTransferFixture.cursor;
import static io.github.q7nm.sencentra.app.FileTransferFixture.delivered;
import static io.github.q7nm.sencentra.app.FileTransferFixture.export;
import static io.github.q7nm.sencentra.app.FileTransferFixture.fileReservations;
import static io.github.q7nm.sencentra.app.FileTransferFixture.offer;
import static io.github.q7nm.sencentra.app.FileTransferFixture.spoolCount;
import static io.github.q7nm.sencentra.app.FileTransferFixture.spoolState;
import static io.github.q7nm.sencentra.app.FileTransferFixture.state;
import static io.github.q7nm.sencentra.app.LoopbackNode.MIB;
import static io.github.q7nm.sencentra.app.LoopbackNode.await;
import static io.github.q7nm.sencentra.app.LoopbackNode.cleared;
import static io.github.q7nm.sencentra.app.LoopbackNode.controls;
import static io.github.q7nm.sencentra.app.LoopbackNode.deliver;
import static io.github.q7nm.sencentra.app.LoopbackNode.newControl;
import static io.github.q7nm.sencentra.app.LoopbackNode.relay;
import static io.github.q7nm.sencentra.app.LoopbackNode.result;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.image.ImageCompression.Mode;
import io.github.q7nm.sencentra.files.storage.FileStoragePolicy;

@Tag("integration")
@Timeout(240)
final class FileDeliveryIT {

    @TempDir
    Path root;

    @Test
    @Tag("file-offers")
    void offlineConsentCancellationAndContactAutoAcceptance() throws Exception {
        byte[] source = bytes(1024);
        Path path = Files.write(root.resolve("sample.bin"), source);
        try (var a = new LoopbackNode(root, "alice");
                var r = new LoopbackNode(root, "relay");
                var b = new LoopbackNode(root, "bob")) {
            relay(a, r, b);
            b.close();
            String transfer = offer(a, b, path);
            a.stored(transfer);
            state(a, transfer, "PENDING");
            assertEquals(0, fileReservations(r));
            a.close();
            b.start();
            state(b, transfer, "PENDING");
            var incoming = b.message(a, transfer);
            assertTrue(incoming.unread());
            assertEquals("sample.bin", incoming.attachment().fileName());
            assertTrue(incoming.attachment().canDecide());
            assertEquals(0, spoolCount(b, transfer));
            var before = controls(b, a);
            assertTrue(result(b.files().decide(transfer, true).completion()));
            assertEquals("RECEIVING", spoolState(b, transfer));
            assertEquals(0, chunks(b, transfer));
            b.stored(newControl(b, a, before));
            b.close();
            a.start();
            state(a, transfer, "ACCEPTED");
            b.start();

            String refused = offer(a, b, path);
            state(b, refused, "PENDING");
            assertTrue(result(b.files().decide(refused, false).completion()));
            state(a, refused, "REJECTED");
            assertEquals(0, spoolCount(b, refused));

            b.close();
            String cancelled = offer(a, b, path);
            a.stored(cancelled);
            before = controls(a, b);
            assertTrue(result(a.files().cancel(cancelled).completion()));
            a.stored(newControl(a, b, before));
            a.close();
            b.start();
            state(b, cancelled, "CANCELLED");
            assertEquals(0, spoolCount(b, cancelled));
            a.start();
            state(a, cancelled, "CANCELLED");
            b.node().getContactService().addContact(a.id(), "trusted");
            var policy = b.node().getFileTransfers().policy();
            result(b.files().setPolicy(new FileStoragePolicy(2 * MIB, policy.quotaBytes(), policy.retentionMillis()))
                    .completion());
            String automatic = offer(a, b, path);
            state(a, automatic, "ACCEPTED");
            state(b, automatic, "ACCEPTED");
            assertTrue(List.of("RECEIVING", "COMPLETE").contains(spoolState(b, automatic)));
            for (var node : List.of(a, b, r))
                assertEquals(0, node.count("SELECT COUNT(*) FROM messages WHERE control=0"));
            assertEquals(0, fileReservations(r));
        }
    }

    @Test
    @Tag("file-offers")
    void attachmentHistoryKeepsReplyAndEditedCaptionAfterRestartAndCopyRemoval() throws Exception {
        byte[] original = bytes(2048);
        Path path = Files.write(root.resolve("history sample.bin"), original);
        try (var a = new LoopbackNode(root, "alice"); var b = new LoopbackNode(root, "bob")) {
            a.connect(b);
            String parent = deliver(a, b, "attachment parent");
            String transfer = result(a.files().offer(b.id(), path, null, parent).completion());
            state(b, transfer, "PENDING");
            var message = b.message(a, transfer);
            assertTrue(message.unread());
            assertEquals(parent, message.replyToMessageId());
            assertEquals("history sample.bin",
                    b.chat().getConversationsPrefix(5, false).getFirst().lastMessage().attachment().fileName());
            assertEquals(1, b.chat().markRead(a.id(), List.of(transfer)));
            a.status(transfer, "READ");
            String caption = "edited caption";
            assertEquals(1L, LoopbackNode.<Long>result(a.chat().editMessage(b.id(), transfer, caption)).longValue());
            await("Caption edit applied", () -> b.message(a, transfer).revision() == 1);
            assertEquals(caption, b.message(a, transfer).text());
            String reply = b.reply(a, transfer, "reply to attachment");
            a.status(reply, "RECEIVED");
            assertEquals(transfer, a.message(b, reply).replyToMessageId());
            assertTrue(result(b.files().decide(transfer, false).completion()));
            state(a, transfer, "REJECTED");
            b.restart();
            var rejected = b.message(a, transfer);
            assertEquals(caption, rejected.text());
            assertEquals("REJECTED", rejected.attachment().state());
            assertEquals(0, spoolCount(b, transfer));

            String completed = accept(a, b, offer(a, b, path));
            complete(a, b, completed);
            Path exported = root.resolve("saved file.bin");
            export(b, completed, exported, original);
            assertTrue(result(b.files().remove(completed).completion()));
            cleared(b, completed);
            b.restart();
            assertFalse(b.message(a, completed).attachment().localCopyAvailable());
            assertTrue(b.message(a, completed).attachment().delivered());
            String removedReply = b.reply(a, completed, "reply to removed file");
            a.status(removedReply, "RECEIVED");
            assertEquals(completed, a.message(b, removedReply).replyToMessageId());
            assertTrue(result(a.files().remove(completed).completion()));
            cleared(a, completed);
            assertTrue(result(a.chat().deleteMessage(b.id(), completed, true)));
            for (var node : List.of(a, b))
                assertDeleted(node, completed);
            assertArrayEquals(original, Files.readAllBytes(path));
            assertArrayEquals(original, Files.readAllBytes(exported));
        }
    }

    @Test
    @Tag("file-offers")
    void activeOffersCanBeRemovedOrDeletedOnlyWithCorrectOwnership() throws Exception {
        Path path = Files.write(root.resolve("active.bin"), bytes(2048));
        try (var a = new LoopbackNode(root, "alice"); var b = new LoopbackNode(root, "bob")) {
            a.connect(b);
            String pending = offer(a, b, path);
            state(b, pending, "PENDING");
            assertFalse(result(b.chat().deleteMessage(a.id(), pending, true)));
            b.status(pending, "RECEIVED");
            assertTrue(result(a.chat().deleteMessage(b.id(), pending, true)));
            for (var node : List.of(a, b))
                assertDeleted(node, pending);
            String active = offer(a, b, path);
            state(b, active, "PENDING");
            assertTrue(result(b.files().remove(active).completion()));
            for (var node : List.of(a, b)) {
                state(node, active, "CANCELLED");
                cleared(node, active);
                assertEquals(0, spoolCount(node, active));
                assertTrue(
                        node.count("SELECT length(attachment_metadata) FROM messages WHERE message_id=?", active) > 29);
            }
            String hidden = offer(a, b, path);
            state(b, hidden, "PENDING");
            assertTrue(result(b.chat().deleteMessage(a.id(), hidden, false)));
            assertDeleted(b, hidden);
            state(a, hidden, "CANCELLED");
            cleared(a, hidden);
            assertTrue(a.count("SELECT length(attachment_metadata) FROM messages WHERE message_id=?", hidden) > 29);
            b.restart();
            b.status(hidden, "DELETED");
        }
    }

    @Test
    @Tag("file-live")
    void routedFileWaitsForConsentAndBothSidesResumeAcrossRestart() throws Exception {
        byte[] original = bytes(2 * CHUNK + 19);
        Path path = Files.write(root.resolve("live file.bin"), original);
        try (var a = new LoopbackNode(root, "alice", "127.0.0.2");
                var r = new LoopbackNode(root, "relay");
                var b = new LoopbackNode(root, "bob", "127.0.0.2")) {
            r.node().setRelayStorageLimits(256 * MIB, 0);
            r.node().setMaxRelayFileBytes(0);
            relay(a, r, b);
            assertRelayOnly(a, b);
            String transfer = offer(a, b, path);
            state(b, transfer, "PENDING");
            assertEquals(0, spoolCount(b, transfer));
            assertEquals(0, cursor(a, transfer));
            accept(a, b, transfer);
            await("Route attempted under zero transit quota",
                    () -> a.count("SELECT next_attempt_at FROM file_offers WHERE transfer_id=?", transfer) > 0);
            assertEquals(0, chunks(b, transfer));
            assertEquals(0, cursor(a, transfer));
            assertTrue(result(a.files().pause(transfer).completion()));
            await("Source pause synchronized", () -> attachment(b, transfer).remotePaused());
            assertTrue(result(b.files().pause(transfer).completion()));
            await("Destination pause synchronized", () -> attachment(a, transfer).remotePaused());
            a.restart();
            r.node().setMaxRelayFileBytes(100 * MIB);
            assertEquals(0, cursor(a, transfer));
            assertEquals(0, chunks(b, transfer));
            assertTrue(result(a.files().resume(transfer).completion()));
            await("Source resumed without clearing receiver pause", () -> !attachment(b, transfer).remotePaused());
            assertTrue(attachment(b, transfer).localPaused());
            assertTrue(result(b.files().resume(transfer).completion()));
            complete(a, b, transfer);
            assertEquals(3, cursor(a, transfer));
            assertEquals(3, chunks(b, transfer));
            assertEquals("COMPLETE", spoolState(b, transfer));
            assertNoRelaySpool(r);
            Path output = root.resolve("live-received.bin");
            export(b, transfer, output, original);
            b.restart();
            assertEquals(3, chunks(b, transfer));
            assertTrue(delivered(b, transfer));

            Path empty = Files.createFile(root.resolve("empty"));
            String emptyId = accept(a, b, offer(a, b, empty));
            complete(a, b, emptyId);
            assertEquals(0, chunks(b, emptyId));
            String cancelled = offer(a, b, path);
            state(b, cancelled, "PENDING");
            assertTrue(result(a.files().cancel(cancelled).completion()));
            state(b, cancelled, "CANCELLED");
            await("Cancel releases spool", () -> spoolCount(a, cancelled) == 0);
            assertArrayEquals(original, Files.readAllBytes(path));
            assertArrayEquals(original, Files.readAllBytes(output));
        }
    }

    @Test
    @Tag("file-images")
    void originalAndCompressedPhotosAreDeliveredWithCorrectBytesAndMetadata() throws Exception {
        byte[] original = IntegrationImages.transparentPng("private-metadata");
        Path source = Files.write(root.resolve("transparent image.png"), original);
        try (var a = new LoopbackNode(root, "alice"); var b = new LoopbackNode(root, "bob")) {
            a.connect(b);
            a.awaitKey(b);
            for (Mode mode : Mode.values()) {
                String id = accept(a, b, result(a.files().offerImage(b.id(), source, mode, "", null).completion()));
                complete(a, b, id);
                Path output = root.resolve(mode + ".png");
                result(b.files().export(id, output).completion());
                byte[] exported = Files.readAllBytes(output);
                if (mode == Mode.ORIGINAL)
                    assertArrayEquals(original, exported);
                else
                    IntegrationImages.verifyCompressed(exported, "private-metadata");
                assertEquals(mode == Mode.COMPRESSED, attachment(b, id).photo());
            }
            assertArrayEquals(original, Files.readAllBytes(source));
        }
    }
}
