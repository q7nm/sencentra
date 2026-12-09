package io.github.q7nm.sencentra.security.session;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.payload.handshake.E2EAuthPayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.E2EReadyPayload;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;

@Tag("component")
@Tag("core-hardening")
@Timeout(180)
final class SessionLifecycleTest {

    private static void checkClosed(SessionKeys keys) throws Exception {
        for (String name : new String[] { "sendKey", "receiveKey" }) {
            var field = SessionKeys.class.getDeclaredField(name);
            field.setAccessible(true);
            byte[] data = (byte[]) Objects.requireNonNull(field.get(keys));
            assertTrue(Arrays.equals(data, new byte[32]), "Owned key not zeroed: " + name);
        }
        try {
            keys.sendKey();
            throw new AssertionError("Closed key readable");
        } catch (IllegalStateException expected) {
            assertTrue("Session keys are closed".equals(expected.getMessage()), "Unexpected closed-key failure");
        }
    }

    private static SessionKeys keys(byte value) {
        byte[] data = new byte[32];
        Arrays.fill(data, value);
        return new SessionKeys(data, data);
    }

    @Test
    void evictionClosesKeys() throws Exception {
        var cache = new SessionKeyCache(2);
        var first = keys((byte) 1);
        var second = keys((byte) 2);
        var third = keys((byte) 3);
        var replacement = keys((byte) 4);
        cache.install("first", first);
        cache.install("second", second);
        try (var evictedSnapshot = cache.find("second").orElseThrow();
                var replacedSnapshot = cache.find("first").orElseThrow()) {
            cache.install("third", third);
            checkClosed(second);
            assertTrue(cache.find("second").isEmpty(), "Evicted key still available");
            var crypto = new EncryptionService();
            byte[] plaintext = { 1, 2, 3 };
            byte[] ciphertext = crypto.encrypt(evictedSnapshot, "message", "source", "destination", plaintext);
            assertTrue(
                    Arrays.equals(plaintext,
                            crypto.decrypt(evictedSnapshot, "message", "source", "destination", ciphertext)),
                    "Eviction corrupted an in-flight cryptographic operation");
            cache.install("first", replacement);
            checkClosed(first);
            assertTrue(replacedSnapshot.sendKey()[0] == 1 && replacedSnapshot.receiveKey()[0] == 1,
                    "Replacement corrupted an in-flight snapshot");
            cache.clear();
            checkClosed(third);
            checkClosed(replacement);
            assertTrue(replacedSnapshot.sendKey()[0] == 1, "Cache close corrupted an in-flight snapshot");
            assertTrue(!cache.contains("first"), "Closed cache retained a session");
        }
        try (var snapshot = keys((byte) 7)) {
            snapshot.close();
            snapshot.close();
            checkClosed(snapshot);
        }
    }

    private static NodeIdentity identity() throws GeneralSecurityException {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return new NodeIdentity(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getPublic().getEncoded())),
                key);
    }

    private static final class TrackingAgreement extends KeyAgreementService {

        private final ArrayList<SessionKeys> derived = new ArrayList<>();

        @Override
        public SessionKeys deriveKeys(HelloSession local, VerifiedHello remote)
                throws GeneralSecurityException, IOException {
            SessionKeys keys = super.deriveKeys(local, remote);
            derived.add(keys);
            return keys;
        }

        SessionKeys last() {
            return derived.getLast();
        }
    }

    private static EndToEndHandshakeService service(NodeIdentity identity, TrackingAgreement agreement,
            PeerStorage storage) {
        return new EndToEndHandshakeService(identity, new HelloService(), new AuthService(), agreement,
                new KeyConfirmationService(), storage);
    }

    @Test
    void handshakesReleaseTemporaryKeys(@TempDir Path root) throws Exception {
        try {
            var database = new DatabaseManager(root.resolve("test.db"));
            database.initializeRuntime();
            var storage = new PeerStorage(database);
            var a = identity();
            var b = identity();
            var aKeys = new TrackingAgreement();
            var bKeys = new TrackingAgreement();
            try (var initiator = service(a, aKeys, storage); var responder = service(b, bKeys, storage)) {
                var state = initiator.beginHandshake(b.nodeId());
                var reply = responder.processHello(state.handshakeId(), a.nodeId(), state.localSession().payload());
                var auth = initiator.processHelloReply(state.handshakeId(), reply);
                initiator.abortHandshake(state.handshakeId());
                checkClosed(aKeys.last());
                responder.abortHandshake(state.handshakeId());

                state = initiator.beginHandshake(b.nodeId());
                reply = responder.processHello(state.handshakeId(), a.nodeId(), state.localSession().payload());
                initiator.processHelloReply(state.handshakeId(), reply);
                initiator.removeExpiredHandshakes(System.nanoTime() + TimeUnit.SECONDS.toNanos(21));
                checkClosed(aKeys.last());
                responder.abortHandshake(state.handshakeId());

                state = initiator.beginHandshake(b.nodeId());
                reply = responder.processHello(state.handshakeId(), a.nodeId(), state.localSession().payload());
                auth = initiator.processHelloReply(state.handshakeId(), reply);
                byte[] invalid = auth.keyConfirmation();
                invalid[0] ^= 1;
                try {
                    responder.processAuth(state.handshakeId(), new E2EAuthPayload(auth.authentication(), invalid));
                    throw new AssertionError("Invalid confirmation accepted");
                } catch (GeneralSecurityException expected) {
                    checkClosed(bKeys.last());
                }
                initiator.abortHandshake(state.handshakeId());
                responder.abortHandshake(state.handshakeId());
                checkClosed(aKeys.last());

                state = initiator.beginHandshake(b.nodeId());
                reply = responder.processHello(state.handshakeId(), a.nodeId(), state.localSession().payload());
                auth = initiator.processHelloReply(state.handshakeId(), reply);
                E2EReadyPayload ready = responder.processAuth(state.handshakeId(), auth).ready();
                initiator.processReady(state.handshakeId(), ready);
                assertTrue(initiator.hasSession(b.nodeId()) && responder.hasSession(a.nodeId()),
                        "Session not installed");
                try (var send = initiator.findSession(b.nodeId()).orElseThrow();
                        var receive = responder.findSession(a.nodeId()).orElseThrow()) {
                    assertTrue(Arrays.equals(send.sendKey(), receive.receiveKey()), "Promoted keys differ");
                    SessionKeys active = aKeys.last();
                    var pending = initiator.beginHandshake(b.nodeId());
                    var pendingReply = responder.processHello(pending.handshakeId(), a.nodeId(),
                            pending.localSession().payload());
                    initiator.processHelloReply(pending.handshakeId(), pendingReply);
                    initiator.close();
                    responder.close();
                    checkClosed(active);
                    checkClosed(aKeys.last());
                    checkClosed(bKeys.last());
                    assertTrue(Arrays.equals(send.sendKey(), receive.receiveKey()), "Shutdown corrupted snapshots");
                }
                assertTrue(initiator.findSession(b.nodeId()).isEmpty(), "Shutdown retained session");
                try {
                    initiator.beginHandshake(b.nodeId());
                    throw new AssertionError("Closed service accepted handshake");
                } catch (IllegalStateException expected) {
                    assertTrue("Handshake service is closed".equals(expected.getMessage()),
                            "Unexpected shutdown error");
                }
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.delete(path);
            }
        }
    }

    @Test
    void closesAndEvictsSessionKeys() throws Exception {
    }
}
