package io.github.q7nm.sencentra.app;

import static io.github.q7nm.sencentra.app.LoopbackNode.await;
import static io.github.q7nm.sencentra.app.LoopbackNode.awaitValue;
import static io.github.q7nm.sencentra.app.LoopbackNode.cleared;
import static io.github.q7nm.sencentra.app.LoopbackNode.result;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import io.github.q7nm.sencentra.messaging.model.FileAttachment;

final class FileTransferFixture {

    static final int CHUNK = 240 * 1024;

    private FileTransferFixture() {
    }

    static byte[] bytes(int size) {
        byte[] value = new byte[size];
        new Random(92817).nextBytes(value);
        return value;
    }

    static String offer(LoopbackNode a, LoopbackNode b, Path path) throws Exception {
        return result(a.files().offer(b.id(), path, "", null).completion());
    }

    static String accept(LoopbackNode a, LoopbackNode b, String id) throws Exception {
        state(b, id, "PENDING");
        assertTrue(result(b.files().decide(id, true).completion()));
        state(a, id, "ACCEPTED");
        return id;
    }

    static void state(LoopbackNode node, String id, String expected) throws Exception {
        await("Offer " + expected,
                () -> expected.equals(node.text("SELECT state FROM file_offers WHERE transfer_id=?", id)));
    }

    static long cursor(LoopbackNode node, String id) throws Exception {
        return node.count("SELECT next_chunk FROM file_offers WHERE transfer_id=?", id);
    }

    static boolean delivered(LoopbackNode node, String id) throws Exception {
        return node.count("SELECT delivered FROM file_offers WHERE transfer_id=?", id) == 1;
    }

    static void complete(LoopbackNode a, LoopbackNode b, String id) throws Exception {
        await("File proof and completion", () -> delivered(a, id) && delivered(b, id));
    }

    static void export(LoopbackNode node, String id, Path output, byte[] bytes) throws Exception {
        result(node.files().export(id, output).completion());
        assertTrue(attachment(node, id).exported());
        assertArrayEquals(bytes, Files.readAllBytes(output));
    }

    static long spoolCount(LoopbackNode node, String id) throws Exception {
        return node.count("SELECT COUNT(*) FROM file_spools WHERE transfer_id=?", id);
    }

    static String spoolState(LoopbackNode node, String id) throws Exception {
        return node.text("SELECT state FROM file_spools WHERE transfer_id=?", id);
    }

    static long chunks(LoopbackNode node, String id) throws Exception {
        return node.count("SELECT COUNT(*) FROM file_spool_chunks WHERE transfer_id=?", id);
    }

    static FileAttachment attachment(LoopbackNode node, String id) throws Exception {
        return awaitValue("Attachment available", () -> result(node.files().attachmentAsync(id)),
                value -> value.isPresent()).orElseThrow();
    }

    static void assertDeleted(LoopbackNode node, String id) throws Exception {
        node.status(id, "DELETED");
        cleared(node, id);
        assertEquals(0, spoolCount(node, id));
        assertEquals(0, node.count("SELECT COUNT(*) FROM file_offers WHERE transfer_id=?", id));
        assertEquals(1, node.count("""
                SELECT COUNT(*) FROM messages WHERE message_id=? AND attachment_metadata IS NULL AND file_offer_record=1
                """, id));
    }

    static void assertRelayOnly(LoopbackNode a, LoopbackNode b) throws Exception {
        assertFalse(a.node().isConnected(b.id()));
        assertFalse(b.node().isConnected(a.id()));
        for (var endpoint : List.of(a, b)) {
            var peer = endpoint == a ? b : a;
            await("Only unreachable address advertised", () -> endpoint.node().getKnownEndpoints(peer.id()).stream()
                    .map(address -> address.host()).distinct().toList().equals(List.of("127.0.0.2")));
        }
    }

    static void assertNoRelaySpool(LoopbackNode relay) throws Exception {
        assertEquals(0, relay.count("SELECT COUNT(*) FROM file_spool_chunks"));
        assertEquals(0, fileReservations(relay));
    }

    static long fileReservations(LoopbackNode relay) throws Exception {
        return relay.count("SELECT COUNT(*) FROM relay_reservations WHERE kind='FILE'");
    }
}
