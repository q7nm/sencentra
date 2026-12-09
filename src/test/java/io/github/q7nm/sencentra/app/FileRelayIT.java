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
import static io.github.q7nm.sencentra.app.FileTransferFixture.offer;
import static io.github.q7nm.sencentra.app.FileTransferFixture.spoolCount;
import static io.github.q7nm.sencentra.app.FileTransferFixture.spoolState;
import static io.github.q7nm.sencentra.app.FileTransferFixture.state;
import static io.github.q7nm.sencentra.app.LoopbackNode.MIB;
import static io.github.q7nm.sencentra.app.LoopbackNode.await;
import static io.github.q7nm.sencentra.app.LoopbackNode.awaitValue;
import static io.github.q7nm.sencentra.app.LoopbackNode.cleared;
import static io.github.q7nm.sencentra.app.LoopbackNode.controls;
import static io.github.q7nm.sencentra.app.LoopbackNode.newControl;
import static io.github.q7nm.sencentra.app.LoopbackNode.relay;
import static io.github.q7nm.sencentra.app.LoopbackNode.result;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.image.ImageCompression.Mode;
import io.github.q7nm.sencentra.messaging.model.FileAttachment.Phase;

@Tag("integration")
@Timeout(300)
final class FileRelayIT {

    private static final String COMMITTED_FILE_RESERVATIONS = """
            SELECT reservation_id FROM relay_reservations
            WHERE kind='FILE' AND committed=1 AND owner_id=? AND destination_id=?
            """;

    @TempDir
    Path root;

    @Test
    @Tag("file-failover")
    void acceptedChunksSurviveLiveRelayFailoverWithoutProgressRegression() throws Exception {
        byte[] source = bytes(32 * CHUNK + 17);
        Path path = Files.write(root.resolve("failover.bin"), source);
        try (var a = endpoint("alice");
                var r = new LoopbackNode(root, "first");
                var s = new LoopbackNode(root, "second");
                var b = endpoint("bob")) {
            for (var relay : List.of(r, s))
                quota(relay, 0);
            r.node().setFileRelayBytesPerSecond(MIB);
            relay(a, r, b);
            assertRelayOnly(a, b);
            String transfer = accept(a, b, offer(a, b, path));
            await("At least one confirmed chunk", () -> cursor(a, transfer) > 0);
            r.node().setMaxRelayFileBytes(0);
            long before = cursor(a, transfer);
            assertTrue(before > 0 && before < 33);
            Map<Integer, byte[]> prefix = ciphertext(b, transfer);
            assertTrue(prefix.size() >= before);
            assertFalse(delivered(a, transfer));
            relay(a, s, b);
            assertRelayOnly(a, b);
            var highest = new AtomicLong(before);
            await("Alternate relay completes the existing transfer", () -> {
                long progress = cursor(a, transfer);
                assertTrue(progress >= highest.getAndSet(progress), "Confirmed progress regressed");
                return delivered(a, transfer) && delivered(b, transfer);
            });
            assertEquals(33, highest.get());
            assertEquals(33, chunks(b, transfer));
            assertUnchanged(prefix, ciphertext(b, transfer));
            assertRelayOnly(a, b);
            assertNoRelaySpool(r);
            assertNoRelaySpool(s);
            export(b, transfer, root.resolve("received.bin"), source);
        }
    }

    @Test
    @Tag("file-offline")
    void replicatedOfflineFileRecoversFromOneRelayAndRetiresBothCopies() throws Exception {
        byte[] source = bytes(2 * CHUNK + 19);
        Path path = Files.write(root.resolve("offline.bin"), source);
        try (var a = endpoint("alice");
                var r = new LoopbackNode(root, "first");
                var s = new LoopbackNode(root, "second");
                var b = endpoint("bob")) {
            prepareOffline(a, r, b);
            prepareOffline(a, s, b);
            String transfer = accept(a, b, offer(a, b, path));
            assertEquals(0, chunks(b, transfer));
            Set<@NonNull String> before = controls(b, a);
            b.close();
            quota(r, 128);
            quota(s, 128);
            await("Two distinct committed replicas",
                    () -> objects(r, a, b).size() == 1 && objects(s, a, b).size() == 1 && a.count("""
                            SELECT COUNT(DISTINCT relay_id) FROM file_shard_placements
                            WHERE transfer_id=? AND state='STORED'
                            """, transfer) == 2);
            assertFalse(delivered(a, transfer));
            assertEquals(0, cursor(a, transfer));
            assertEquals(3, chunks(a, transfer));
            a.close();
            r.close();
            s.restart();
            assertEquals(1, objects(s, a, b).size());
            b.start();
            await("Recovered file with sender and first relay offline", () -> delivered(b, transfer));
            assertEquals("COMPLETE", spoolState(b, transfer));
            export(b, transfer, root.resolve("received.bin"), source);
            receipt(s, a, b);
            assertTrue(objects(s, a, b).isEmpty());
            String finalProof = newControl(b, a, before);
            b.stored(finalProof);
            b.close();
            a.start();
            await("Sender accepts final proof while recipient is offline", () -> delivered(a, transfer));
            assertEquals(3, cursor(a, transfer));
            assertEquals(1, a.count("SELECT COUNT(*) FROM messages WHERE message_id=?", finalProof));
            r.start();
            b.start();
            receipt(r, a, b);
            assertTrue(objects(r, a, b).isEmpty());
            assertEquals(3, chunks(b, transfer));
            assertArrayEquals(source, Files.readAllBytes(path));
        }
    }

    @Test
    @Tag("file-offline")
    void selectiveTailReceiptSurvivesRestartThenLiveRouteSuppliesOnlyMissingHead() throws Exception {
        byte[] source = bytes(8 * CHUNK);
        Path path = Files.write(root.resolve("mixed.bin"), source);
        try (var a = endpoint("alice");
                var r = new LoopbackNode(root, "head");
                var s = new LoopbackNode(root, "tail");
                var b = endpoint("bob")) {
            prepareOffline(a, r, b);
            prepareOffline(a, s, b);
            assertRelayOnly(a, b);
            String transfer = accept(a, b, offer(a, b, path));
            b.close();
            quota(r, 1);
            String head = shard(a, r, transfer, source.length, 0);
            quota(s, 1);
            String tail = shard(a, s, transfer, source.length, 4);
            assertEquals(2, a.count("""
                    SELECT COUNT(*) FROM file_shard_placements WHERE transfer_id=? AND state='STORED'
                    """, transfer));
            assertEquals(0, cursor(a, transfer));
            assertFalse(delivered(a, transfer));
            a.close();
            r.close();
            b.start();
            await("Tail imported out of order", () -> ciphertext(b, transfer).keySet().equals(Set.of(4, 5, 6, 7)));
            receipt(s, tail);
            assertEquals(0, s.count("SELECT COUNT(*) FROM relay_reservations WHERE reservation_id=?", tail));
            assertFalse(delivered(b, transfer));
            assertEquals("RECEIVING", spoolState(b, transfer));
            assertEquals(4L * CHUNK, attachment(b, transfer).confirmedBytes());
            assertEquals(Phase.TRANSFERRING, attachment(b, transfer).phase());
            var tailCiphertext = ciphertext(b, transfer);
            b.restart();
            assertUnchanged(tailCiphertext, ciphertext(b, transfer));
            quota(s, 0);
            a.start();
            await("Sender consumes selective receipt", () -> a.column("""
                    SELECT chunk_index FROM file_chunk_confirmations WHERE transfer_id=? ORDER BY chunk_index
                    """, Integer.class, transfer).equals(List.of(4, 5, 6, 7)));
            assertEquals(0, cursor(a, transfer));
            assertEquals(4L * CHUNK, attachment(a, transfer).confirmedBytes());
            assertEquals(Phase.TRANSFERRING, attachment(a, transfer).phase());
            s.node().setMaxRelayFileBytes(100 * MIB);
            complete(a, b, transfer);
            assertEquals(8, cursor(a, transfer));
            assertEquals(0, a.count("SELECT COUNT(*) FROM file_chunk_confirmations WHERE transfer_id=?", transfer));
            var finalCiphertext = ciphertext(b, transfer);
            assertEquals(Set.of(0, 1, 2, 3, 4, 5, 6, 7), finalCiphertext.keySet());
            assertUnchanged(tailCiphertext, finalCiphertext);
            export(b, transfer, root.resolve("mixed-received.bin"), source);
            r.start();
            receipt(r, head);
            assertEquals(0, r.count("SELECT COUNT(*) FROM relay_reservations WHERE reservation_id=?", head));
            assertUnchanged(finalCiphertext, ciphertext(b, transfer));
            assertArrayEquals(source, Files.readAllBytes(path));
        }
    }

    @Test
    @Tag("file-images")
    void offlinePhotoKeepsCaptionAndReferenceAfterEncryptedCopyIsRemoved() throws Exception {
        String metadata = "private-offline-image";
        byte[] original = IntegrationImages.transparentPng(metadata);
        Path source = Files.write(root.resolve("offline image.png"), original);
        try (var a = endpoint("alice"); var r = new LoopbackNode(root, "relay"); var b = endpoint("bob")) {
            prepareOffline(a, r, b);
            String id = result(a.files().offerImage(b.id(), source, Mode.COMPRESSED, "", null).completion());
            state(b, id, "PENDING");
            String caption = "edited offline caption";
            assertEquals(1L, LoopbackNode.<Long>result(a.chat().editMessage(b.id(), id, caption)).longValue());
            await("Caption persisted", () -> b.message(a, id).revision() == 1);
            assertTrue(b.message(a, id).unread());
            assertEquals(0, spoolCount(b, id));
            accept(a, b, id);
            var before = controls(b, a);
            b.close();
            quota(r, 128);
            String reservation = awaitValue("Offline encrypted photo",
                    () -> r.text(COMMITTED_FILE_RESERVATIONS, a.id(), b.id()), value -> !value.isEmpty());
            assertFalse(delivered(a, id));
            a.close();
            b.start();
            await("Recovered photo with sender offline", () -> delivered(b, id));
            receipt(r, reservation);
            assertEquals(0, r.count("SELECT COUNT(*) FROM relay_reservations WHERE reservation_id=?", reservation));
            b.stored(newControl(b, a, before));
            Path exported = root.resolve("offline-export.png");
            result(b.files().export(id, exported).completion());
            byte[] compressed = Files.readAllBytes(exported);
            IntegrationImages.verifyCompressed(compressed, metadata);
            assertTrue(result(b.files().remove(id).completion()));
            cleared(b, id);
            assertEquals(0, spoolCount(b, id));
            b.restart();
            var incoming = b.message(a, id);
            assertEquals(caption, incoming.text());
            assertEquals("offline image-compressed.png", incoming.attachment().fileName());
            assertTrue(incoming.attachment().delivered());
            assertFalse(incoming.attachment().localCopyAvailable());
            String reply = b.reply(a, id, "offline image reply");
            b.stored(reply);
            b.close();
            a.start();
            await("Sender received offline completion", () -> delivered(a, id));
            a.status(reply, "RECEIVED");
            assertEquals(id, a.message(b, reply).replyToMessageId());
            assertEquals(1, a.chat().markRead(b.id(), List.of(reply)));
            await("Reply receipt queued before remote deletion", () -> a.count("""
                    SELECT COUNT(*) FROM messages WHERE message_id=? AND unread=0 AND read_receipt_pending=0
                    """, reply) == 1);
            before = controls(a, b);
            assertTrue(result(a.chat().deleteMessage(b.id(), id, true)));
            a.stored(newControl(a, b, before));
            a.close();
            b.start();
            for (var node : List.of(a, b)) {
                assertDeleted(node, id);
                assertEquals(0, node.count("SELECT COUNT(*) FROM message_edits WHERE message_id=?", id));
            }
            assertEquals(1, b.count("SELECT COUNT(*) FROM messages WHERE message_id=?", reply));
            assertArrayEquals(original, Files.readAllBytes(source));
            assertArrayEquals(compressed, Files.readAllBytes(exported));
        }
    }

    private LoopbackNode endpoint(String name) throws Exception {
        return new LoopbackNode(root, name, "127.0.0.2");
    }

    private static void prepareOffline(LoopbackNode a, LoopbackNode r, LoopbackNode b) throws Exception {
        quota(r, 0);
        r.node().setMaxRelayFileBytes(0);
        relay(a, r, b);
    }

    private static void quota(LoopbackNode r, long fileMiB) throws Exception {
        r.node().setRelayStorageLimits(256 * MIB, fileMiB * MIB);
    }

    private static List<@NonNull String> objects(LoopbackNode r, LoopbackNode a, LoopbackNode b) throws Exception {
        return r.column(COMMITTED_FILE_RESERVATIONS, String.class, a.id(), b.id());
    }

    private static void receipt(LoopbackNode r, String reservation) throws Exception {
        await("Durable file receipt",
                () -> r.count("SELECT COUNT(*) FROM relay_file_receipts WHERE reservation_id=?", reservation) == 1);
    }

    private static void receipt(LoopbackNode r, LoopbackNode a, LoopbackNode b) throws Exception {
        await("Durable file receipt",
                () -> r.count("SELECT COUNT(*) FROM relay_file_receipts WHERE sender_id=? AND recipient_id=?", a.id(),
                        b.id()) == 1);
    }

    private static String shard(LoopbackNode a, LoopbackNode r, String transfer, long size, int first)
            throws Exception {
        String reservation = awaitValue("Committed selective shard", () -> {
            String id = a.text(
                    """
                            SELECT reservation_id FROM file_shard_placements WHERE transfer_id=? AND relay_id=? AND state='STORED'
                            """,
                    transfer, r.id());
            return !id.isEmpty() && r.count("SELECT committed FROM relay_reservations WHERE reservation_id=?", id) == 1
                    ? id
                    : "";
        }, value -> !value.isEmpty());
        byte[] header = a.column("""
                SELECT header FROM file_shard_placements WHERE transfer_id=? AND relay_id=? AND reservation_id=?
                """, byte[].class, transfer, r.id(), reservation).getFirst();
        assertEquals(304, header.length);
        assertArrayEquals(new byte[] { 'S', 'S', 'H', '1' }, Arrays.copyOf(header, 4));
        ByteBuffer fields = ByteBuffer.wrap(header);
        assertEquals(size, fields.getLong(132));
        assertEquals(first, fields.getInt(140));
        assertEquals(4, fields.getInt(144));
        assertTrue(r.count("SELECT SUM(reserved_bytes) FROM relay_reservations WHERE kind='FILE'") <= MIB);
        return reservation;
    }

    private static Map<Integer, byte[]> ciphertext(LoopbackNode node, String transfer) throws Exception {
        var encrypted = new LinkedHashMap<Integer, byte[]>();
        try (var connection = node.database.getConnection(); var query = connection.prepareStatement("""
                SELECT chunk_index,ciphertext FROM file_spool_chunks WHERE transfer_id=? ORDER BY chunk_index
                """)) {
            query.setString(1, transfer);
            try (var rows = query.executeQuery()) {
                while (rows.next())
                    encrypted.put(rows.getInt(1), rows.getBytes(2));
            }
        }
        return encrypted;
    }

    private static void assertUnchanged(Map<Integer, byte[]> before, Map<Integer, byte[]> after) {
        before.forEach((index, bytes) -> assertArrayEquals(bytes, after.get(index), "Chunk " + index));
    }
}
