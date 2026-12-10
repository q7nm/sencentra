package io.github.q7nm.sencentra.network.relay;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;

@Tag("unit")
@Tag("file-upload")
@Timeout(180)
final class RelayProtocolTest {

    private static void checkEnvelope() {
        String peer = "a".repeat(64), local = "b".repeat(64), other = "c".repeat(64);
        String request = "request";
        String error = "Invalid relay packet";
        RelayProtocol.requireDirect(new Packet(PacketType.STORAGE_QUERY, peer, local, request, 0, List.of(), 0, null),
                peer, local, error);
        for (Packet packet : List.of(new Packet(PacketType.STORAGE_QUERY, other, local, request, 0, List.of(), 0, null),
                new Packet(PacketType.STORAGE_QUERY, peer, other, request, 0, List.of(), 0, null),
                new Packet(PacketType.STORAGE_QUERY, peer, null, request, 0, List.of(), 0, null),
                new Packet(PacketType.STORAGE_QUERY, peer, local, null, 0, List.of(), 0, null),
                new Packet(PacketType.STORAGE_QUERY, peer, local, request, 1, List.of(), 0, null),
                new Packet(PacketType.STORAGE_QUERY, peer, local, request, 0, List.of(peer), 0, null),
                new Packet(PacketType.STORAGE_QUERY, peer, local, request, 0, List.of(), 1, null))) {
            try {
                RelayProtocol.requireDirect(packet, peer, local, error);
                throw new AssertionError("Invalid envelope accepted");
            } catch (SecurityException expected) {
                assertTrue(error.equals(expected.getMessage()), "Envelope rejection changed");
            }
        }
    }

    @Test
    void signaturesBindRequestsAndOwners() throws Exception {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var identity = new NodeIdentity("a".repeat(64), generator.generateKeyPair());
        var other = generator.generateKeyPair();
        byte[] data = { 1, 2, 3 };
        byte[] signed = RelayProtocol.sign(identity, data);
        var reference = Signature.getInstance("Ed25519");
        reference.initSign(identity.keyPair().getPrivate());
        reference.update(data);
        assertTrue(Arrays.equals(signed, reference.sign()), "Signature differs from JCA reference");
        assertTrue(RelayProtocol.verify(identity.keyPair().getPublic(), data, signed), "Valid signature rejected");
        assertTrue(!RelayProtocol.verify(other.getPublic(), data, signed), "Wrong signer accepted");
        assertTrue(!RelayProtocol.verify(identity.keyPair().getPublic(), new byte[] { 1, 2, 4 }, signed),
                "Modified payload accepted");
        assertTrue(!RelayProtocol.verify(identity.keyPair().getPublic(), data, null), "Missing signature accepted");
        assertTrue(!RelayProtocol.verify(identity.keyPair().getPublic(), data, new byte[63]),
                "Short signature accepted");
        assertTrue(!RelayProtocol.verify(identity.keyPair().getPublic(), data, new byte[65]),
                "Long signature accepted");
    }

    @Test
    void pendingRequestsAreBounded() throws Exception {
        var pending = new RelayPendingRequests<String>(2, 60);
        var first = new CompletableFuture<Boolean>();
        var second = new CompletableFuture<Boolean>();
        var third = new CompletableFuture<Boolean>();
        assertTrue(pending.register("one", "first", first) && pending.register("two", "second", second),
                "Pending admission failed");
        assertTrue(!pending.register("three", "third", third) && pending.get("three") == null && !third.isDone(),
                "Pending limit ignored");
        assertTrue("first".equals(pending.get("one")), "Pending lookup failed");
        first.complete(true);
        assertTrue(pending.get("one") == null && pending.register("three", "third", third),
                "Completion did not free slot");
        second.completeExceptionally(new IOException("send failure"));
        third.cancel(false);
        assertTrue(pending.get("two") == null && pending.get("three") == null, "Failure/cancellation leaked entries");
        var replacement = new CompletableFuture<Boolean>();
        var previous = new CompletableFuture<Boolean>();
        assertTrue(pending.register("same", "old", previous) && pending.register("same", "new", replacement),
                "Replacement behavior changed");
        previous.complete(true);
        assertTrue("new".equals(pending.get("same")), "Old completion removed replacement");
        replacement.complete(true);
        assertTrue(pending.get("same") == null, "Replacement leaked");
        var other = new RelayPendingRequests<String>(1, 60);
        var independent = new CompletableFuture<Boolean>();
        assertTrue(other.register("one", "independent", independent) && pending.get("one") == null,
                "Registries share state");
        independent.cancel(false);

        var expiring = new RelayPendingRequests<String>(1, 1);
        var timeout = new CompletableFuture<Boolean>();
        assertTrue(expiring.register("timeout", "entry", timeout), "Timeout registration failed");
        try {
            timeout.get(5, TimeUnit.SECONDS);
            throw new AssertionError("Timeout did not fire");
        } catch (ExecutionException expected) {
            assertTrue(expected.getCause() instanceof TimeoutException, "Unexpected timeout failure");
        }
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (expiring.get("timeout") != null && System.nanoTime() < until)
            Thread.sleep(1);
        assertTrue(expiring.get("timeout") == null, "Timed-out entry leaked");
    }

    @Test
    void concurrentAdmissionRespectsCapacity() throws Exception {
        var pending = new RelayPendingRequests<String>(8, 60);
        var start = new CountDownLatch(1);
        var futures = new ArrayList<CompletableFuture<Boolean>>();
        try (var workers = Executors.newFixedThreadPool(8)) {
            var admissions = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 32; i++) {
                String id = Integer.toString(i);
                var result = new CompletableFuture<Boolean>();
                futures.add(result);
                admissions.add(workers.submit(() -> {
                    start.await();
                    return pending.register(id, id, result);
                }));
            }
            start.countDown();
            int accepted = 0;
            for (var admission : admissions) {
                if (Boolean.TRUE.equals(admission.get(5, TimeUnit.SECONDS)))
                    accepted++;
            }
            assertTrue(accepted == 8, "Concurrent admission exceeded or missed bound");
            for (var future : futures)
                future.cancel(false);
            for (int i = 0; i < 32; i++)
                assertTrue(pending.get(Integer.toString(i)) == null, "Concurrent admission leaked entry");
        }
    }

    @Test
    void authenticatesRelayRequestsAndBoundsAdmission() throws Exception {
        checkEnvelope();
    }
}
