package io.github.q7nm.sencentra.app;

import static io.github.q7nm.sencentra.app.LoopbackNode.MIB;
import static io.github.q7nm.sencentra.app.LoopbackNode.assertNoTraffic;
import static io.github.q7nm.sencentra.app.LoopbackNode.await;
import static io.github.q7nm.sencentra.app.LoopbackNode.awaitValue;
import static io.github.q7nm.sencentra.app.LoopbackNode.cleared;
import static io.github.q7nm.sencentra.app.LoopbackNode.controls;
import static io.github.q7nm.sencentra.app.LoopbackNode.countMessage;
import static io.github.q7nm.sencentra.app.LoopbackNode.deliver;
import static io.github.q7nm.sencentra.app.LoopbackNode.newControl;
import static io.github.q7nm.sencentra.app.LoopbackNode.relay;
import static io.github.q7nm.sencentra.app.LoopbackNode.result;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.routing.RelayPolicy;

@Tag("integration")
@Timeout(240)
final class MessagingDeliveryIT {

    @TempDir
    Path root;

    @Test
    @Tag("core")
    @Timeout(480)
    void offlineDeliverySurvivesRestartsAndZeroQuotaThenKeepsLiveAndOfflineReceipts() throws Exception {
        try (var a = new LoopbackNode(root, "alice");
                var r = new LoopbackNode(root, "relay");
                var b = new LoopbackNode(root, "bob")) {
            relay(a, r, b);
            b.close();
            String original = "encrypted offline history";
            String message = a.send(b, original);
            String reservation = awaitValue("Committed encrypted message", () -> r.text("""
                    SELECT reservation_id FROM relay_reservations
                    WHERE owner_id=? AND destination_id=? AND committed=1 AND kind='MESSAGE'
                    """, a.id(), b.id()), value -> !value.isEmpty());
            a.stored(message);
            assertNotEquals("DELIVERED", a.text("SELECT status FROM messages WHERE message_id=?", message));
            for (byte[] chunk : r.column("SELECT ciphertext FROM relay_chunks WHERE reservation_id=?", byte[].class,
                    reservation))
                assertFalse(new String(chunk, StandardCharsets.ISO_8859_1).contains(original));
            a.close();
            r.node().setRelayStorageLimits(0, 0);
            r.restart();
            assertEquals(1, r.count("SELECT COUNT(*) FROM relay_reservations WHERE reservation_id=?", reservation));
            b.start();
            b.status(message, "RECEIVED");
            await("Relay persisted signed delivery receipt",
                    () -> r.count("SELECT COUNT(*) FROM relay_receipts WHERE reservation_id=? AND message_id=?",
                            reservation, message) == 1);
            assertEquals(0, r.count("SELECT COUNT(*) FROM relay_reservations WHERE reservation_id=?", reservation));
            assertEquals(0, r.count("SELECT COUNT(*) FROM relay_chunks WHERE reservation_id=?", reservation));
            assertEquals(original, b.message(a, message).text());
            assertEquals(1, b.chat().markRead(a.id(), List.of(message)));
            b.close();
            a.start();
            a.status(message, "DELIVERED");
            b.start();
            String live = a.send(b, "live after successful restart");
            b.status(live, "RECEIVED");
            a.status(live, "DELIVERED");
            assertEquals(0, r.count("SELECT COUNT(*) FROM relay_reservations"));
            String liveReply = b.reply(a, live, "live reply");
            a.status(liveReply, "RECEIVED");
            b.status(liveReply, "DELIVERED");
            assertEquals(live, a.message(b, liveReply).replyToMessageId());
            assertEquals(1, a.chat().markRead(b.id(), List.of(liveReply)));
            b.status(liveReply, "READ");
            a.status(message, "READ");

            r.node().setRelayStorageLimits(16 * MIB, 0);
            a.close();
            String offlineReply = b.reply(a, message, "offline reply");
            b.stored(offlineReply);
            b.close();
            a.start();
            a.status(offlineReply, "RECEIVED");
            assertEquals(message, a.message(b, offlineReply).replyToMessageId());
            assertEquals(1, a.chat().markRead(b.id(), List.of(offlineReply)));
            await("Receipt placed through storage relay", () -> a.count("""
                    SELECT COUNT(*) FROM messages m JOIN offline_placements p ON p.message_id=m.message_id
                    WHERE m.control=1 AND m.destination_id=? AND m.unread=0 AND p.state='STORED'
                    """, b.id()) > 0);
            a.close();
            b.start();
            b.status(offlineReply, "READ");
            a.start();
            assertEquals(1L,
                    LoopbackNode.<Long>result(b.chat().editMessage(a.id(), offlineReply, "live edit")).longValue());
            await("Live revision applied", () -> a.message(b, offlineReply).revision() == 1);
            assertEquals("live edit", a.message(b, offlineReply).text());
            String liveEdit = b.text("SELECT message_id FROM messages WHERE depends_on=?", offlineReply);
            b.status(liveEdit, "DELIVERED");
            a.close();
            assertEquals(2L,
                    LoopbackNode.<Long>result(b.chat().editMessage(a.id(), offlineReply, "offline edit")).longValue());
            String offlineEdit = b.text("SELECT message_id FROM messages WHERE depends_on=? AND message_id<>?",
                    offlineReply, liveEdit);
            b.stored(offlineEdit);
            b.close();
            a.start();
            await("Offline revision applied without author", () -> a.message(b, offlineReply).revision() == 2);
            assertEquals("offline edit", a.message(b, offlineReply).text());
            assertEquals(message, a.message(b, offlineReply).replyToMessageId());
            b.start();
            b.status(offlineEdit, "DELIVERED");

            assertTrue(result(b.chat().deleteMessage(a.id(), live, false)));
            b.status(live, "DELETED");
            assertNotEquals("DELETED", a.message(b, live).status());
            cleared(b, live);
            assertTrue(result(b.chat().deleteMessage(a.id(), offlineReply, true)));
            for (var node : List.of(a, b)) {
                node.status(offlineReply, "DELETED");
                cleared(node, offlineReply);
                assertEquals(0, node.count("SELECT COUNT(*) FROM message_edits WHERE message_id=?", offlineReply));
            }
            a.close();
            Set<@NonNull String> before = controls(b, a);
            assertTrue(result(b.chat().deleteMessage(a.id(), liveReply, true)));
            String deletion = newControl(b, a, before);
            b.stored(deletion);
            b.close();
            a.start();
            a.status(liveReply, "DELETED");
            cleared(a, liveReply);
            b.start();
            b.status(deletion, "DELIVERED");
        }
    }

    @Test
    @Tag("typing")
    void typingIsEphemeralAndExpiresWithoutCreatingMessagesOrRelayObjects() throws Exception {
        try (var a = new LoopbackNode(root, "alice");
                var r = new LoopbackNode(root, "relay");
                var b = new LoopbackNode(root, "bob")) {
            relay(a, r, b);
            assertFalse(result(a.chat().setTyping(b.id(), true)));
            result(a.chat().prepareConversation(b.id()));
            assertTrue(result(a.chat().setTyping(b.id(), true)));
            await("Typing starts", () -> b.chat().getTypingPeers().contains(a.id()));
            assertTrue(result(a.chat().setTyping(b.id(), false)));
            await("Typing stops", () -> !b.chat().getTypingPeers().contains(a.id()));
            await("Typing start accepted after rate limit", () -> result(a.chat().setTyping(b.id(), true)));
            await("Typing restarts", () -> b.chat().getTypingPeers().contains(a.id()));
            await("Typing expires", () -> !b.chat().getTypingPeers().contains(a.id()));
            assertNoTraffic(a, r, b);
            b.restart();
            assertFalse(b.chat().getTypingPeers().contains(a.id()));
            deliver(a, b, "live after typing");
        }
    }

    @Test
    @Tag("session-recovery")
    void crossedTrafficAndRestartRecoverSecureSessionOnRelayOnlyRoute() throws Exception {
        try (var a = new LoopbackNode(root, "alice", "127.0.0.2");
                var r = new LoopbackNode(root, "relay");
                var b = new LoopbackNode(root, "bob", "127.0.0.2")) {
            r.node().setRelayStorageLimits(0, 0);
            relay(a, r, b);
            assertTimeout(Objects.requireNonNull(Duration.ofSeconds(20)), () -> {
                var sendingA = a.chat().sendMessage(b.id(), "crossed-a");
                var sendingB = b.chat().sendMessage(a.id(), "crossed-b");
                String idA = result(sendingA), idB = result(sendingB);
                a.status(idA, "DELIVERED");
                b.status(idA, "RECEIVED");
                b.status(idB, "DELIVERED");
                a.status(idB, "RECEIVED");
                assertEquals(1, countMessage(b, idA));
                assertEquals(1, countMessage(a, idB));
            });
            for (int attempt = 1; attempt <= 2; attempt++) {
                b.restart();
                if (!b.node().isConnected(r.id()))
                    b.connect(r);
                String text = "recover stale peer session " + attempt;
                assertTimeout(Objects.requireNonNull(Duration.ofSeconds(20)), () -> {
                    String message = deliver(a, b, text);
                    assertEquals(1, countMessage(b, message));
                });
                assertTrue(a.node().isConnected(r.id()));
                assertTrue(b.node().isConnected(r.id()));
                assertFalse(a.node().isConnected(b.id()));
                assertFalse(b.node().isConnected(a.id()));
                assertEquals(0, r.count("SELECT COUNT(*) FROM relay_reservations"));
                if (attempt == 1)
                    Thread.sleep(Duration.ofSeconds(5));
            }
            deliver(b, a, "reply on restored session");
            assertFalse(a.node().isConnected(b.id()));
            assertFalse(b.node().isConnected(a.id()));
            assertEquals(0, r.count("SELECT COUNT(*) FROM relay_reservations"));
        }
    }

    @Test
    @Tag("text-relay")
    void disabledRelayIsReplacedWithAnAuthorizedRelayAndForwardedTextKeepsItsFlag() throws Exception {
        try (var a = new LoopbackNode(root, "alice", "127.0.0.2");
                var r = new LoopbackNode(root, "first");
                var s = new LoopbackNode(root, "second");
                var b = new LoopbackNode(root, "bob", "127.0.0.2")) {
            r.node().setRelayStorageLimits(0, 0);
            s.node().setRelayStorageLimits(0, 0);
            relay(a, r, b);
            String original = deliver(a, b, "relay original");
            String forwarded = result(b.chat().forwardText(a.id(), original, a.id()));
            a.status(forwarded, "RECEIVED");
            assertTrue(a.message(b, forwarded).forwarded());
            assertEquals("relay original", a.message(b, forwarded).text());
            r.node().setTextRelayPolicy(new RelayPolicy.TextPolicy(false, false, 0));
            deliver(r, a, "relay can still send its own messages");
            relay(a, s, b);
            s.awaitKey(a);
            s.awaitKey(b);
            s.node().getContactService().addContact(a.id(), "authorized");
            s.node().setTextRelayPolicy(new RelayPolicy.TextPolicy(true, true, 0));
            a.node().setAvoidedRelay(r.id(), true);
            deliver(a, b, "through authorized alternative");
            assertFalse(a.node().isConnected(b.id()));
            assertEquals(0, r.count("SELECT COUNT(*) FROM relay_reservations"));
            assertEquals(0, s.count("SELECT COUNT(*) FROM relay_reservations"));
        }
    }
}
