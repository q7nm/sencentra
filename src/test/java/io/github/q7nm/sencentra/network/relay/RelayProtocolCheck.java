package io.github.q7nm.sencentra.network.relay;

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

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;

public final class RelayProtocolCheck {

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    private static void checkEnvelope() {
        String peer = "a".repeat(64), local = "b".repeat(64), other = "c".repeat(64);
        String request = "request";
        String error = "Invalid relay packet";
        RelayProtocol.requireDirect(new Packet(PacketType.STORAGE_QUERY, peer, local, request, 0, List.of(), 0, null),
                peer, local, error);
        for (Packet packet : List.of(
                new Packet(PacketType.STORAGE_QUERY, other, local, request, 0, List.of(), 0, null),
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
                check(error.equals(expected.getMessage()), "Envelope rejection changed");
            }
        }
    }

    private static void checkSignatures() throws Exception {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var identity = new NodeIdentity("a".repeat(64), generator.generateKeyPair());
        var other = generator.generateKeyPair();
        byte[] data = { 1, 2, 3 };
        byte[] signed = RelayProtocol.sign(identity, data);
        var reference = Signature.getInstance("Ed25519");
        reference.initSign(identity.keyPair().getPrivate());
        reference.update(data);
        check(Arrays.equals(signed, reference.sign()), "Signature differs from JCA reference");
        check(RelayProtocol.verify(identity.keyPair().getPublic(), data, signed), "Valid signature rejected");
        check(!RelayProtocol.verify(other.getPublic(), data, signed), "Wrong signer accepted");
        check(!RelayProtocol.verify(identity.keyPair().getPublic(), new byte[] { 1, 2, 4 }, signed),
                "Modified payload accepted");
        check(!RelayProtocol.verify(identity.keyPair().getPublic(), data, null), "Missing signature accepted");
        check(!RelayProtocol.verify(identity.keyPair().getPublic(), data, new byte[63]), "Short signature accepted");
        check(!RelayProtocol.verify(identity.keyPair().getPublic(), data, new byte[65]), "Long signature accepted");
    }

    private static void checkPending() throws Exception {
        var pending = new RelayPendingRequests<String>(2, 60);
        var first = new CompletableFuture<Boolean>();
        var second = new CompletableFuture<Boolean>();
        var third = new CompletableFuture<Boolean>();
        check(pending.register("one", "first", first) && pending.register("two", "second", second),
                "Pending admission failed");
        check(!pending.register("three", "third", third) && pending.get("three") == null && !third.isDone(),
                "Pending limit ignored");
        check("first".equals(pending.get("one")), "Pending lookup failed");
        first.complete(true);
        check(pending.get("one") == null && pending.register("three", "third", third), "Completion did not free slot");
        second.completeExceptionally(new IOException("send failure"));
        third.cancel(false);
        check(pending.get("two") == null && pending.get("three") == null, "Failure/cancellation leaked entries");
        var replacement = new CompletableFuture<Boolean>();
        var previous = new CompletableFuture<Boolean>();
        check(pending.register("same", "old", previous) && pending.register("same", "new", replacement),
                "Replacement behavior changed");
        previous.complete(true);
        check("new".equals(pending.get("same")), "Old completion removed replacement");
        replacement.complete(true);
        check(pending.get("same") == null, "Replacement leaked");
        var other = new RelayPendingRequests<String>(1, 60);
        var independent = new CompletableFuture<Boolean>();
        check(other.register("one", "independent", independent) && pending.get("one") == null,
                "Registries share state");
        independent.cancel(false);

        var expiring = new RelayPendingRequests<String>(1, 1);
        var timeout = new CompletableFuture<Boolean>();
        check(expiring.register("timeout", "entry", timeout), "Timeout registration failed");
        try {
            timeout.get(5, TimeUnit.SECONDS);
            throw new AssertionError("Timeout did not fire");
        } catch (ExecutionException expected) {
            check(expected.getCause() instanceof TimeoutException, "Unexpected timeout failure");
        }
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (expiring.get("timeout") != null && System.nanoTime() < until)
            Thread.sleep(1);
        check(expiring.get("timeout") == null, "Timed-out entry leaked");
    }

    private static void checkConcurrentAdmission() throws Exception {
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
            check(accepted == 8, "Concurrent admission exceeded or missed bound");
            for (var future : futures)
                future.cancel(false);
            for (int i = 0; i < 32; i++)
                check(pending.get(Integer.toString(i)) == null, "Concurrent admission leaked entry");
        }
    }

    public static void main(String[] args) throws Exception {
        checkEnvelope();
        checkSignatures();
        checkPending();
        checkConcurrentAdmission();
        System.out.println("Relay protocol and bounded pending requests PASS");
    }
}
