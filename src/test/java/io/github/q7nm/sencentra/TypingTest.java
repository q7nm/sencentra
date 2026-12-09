package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.q7nm.sencentra.messaging.typing.TypingState;
import io.github.q7nm.sencentra.protocol.payload.messaging.TypingPayload;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.session.SessionKeys;

@Tag("unit")
@Tag("typing")
@Timeout(180)
final class TypingTest {

    @Test
    void ignoresReplaysAndExpiresTypingWithoutRefresh() {
        String a = "a".repeat(64);
        String b = "b".repeat(64);
        long now = 100_000;
        var state = new TypingState();
        assertTrue(state.receive(a, now, true, now), "start missing");
        assertTrue(state.activePeers(now).contains(a), "start not active");
        assertTrue(!state.receive(a, now, false, now + 1), "replay accepted");
        assertTrue(!state.receive(a, now + 2000, true, now + 2000), "refresh emitted duplicate event");
        assertTrue(state.activePeers(now + 6000).contains(a), "refresh did not extend expiry");
        assertTrue(state.receive(a, now + 3000, false, now + 3000), "stop missing");
        assertTrue(!state.receive(a, now + 2500, true, now + 3001), "out-of-order start accepted");
        assertTrue(state.activePeers(now + 3001).isEmpty(), "stop lost");
        assertTrue(!state.receive(a, now, true, now + 6000), "expired signal accepted");
        assertTrue(!state.receive(a, now + 9000, true, now + 6000), "future signal accepted");
        assertTrue(state.receive(b, now + 6000, true, now + 6000), "second peer start missing");
        assertTrue(state.expire(now + 12000), "expiry event missing");
        assertTrue(state.activePeers(now + 12000).isEmpty(), "expiry failed");
        assertTrue(state.receive(b, now + 13000, true, now + 13000), "restart missing");
        assertTrue(state.clearPeer(b), "disconnect did not clear");
        assertTrue(!state.receive(b, now + 13000, true, now + 13001), "disconnect replay accepted");
        assertTrue(state.activePeers(now + 13001).isEmpty(), "disconnect state active");

    }

    @Test
    void typingCiphertextBindsPacketPurposeAndPeerOrder() throws Exception {
        String a = "a".repeat(64), b = "b".repeat(64);
        long now = 100_000;
        byte[] keyA = new byte[32];
        byte[] keyB = new byte[32];
        Arrays.fill(keyA, (byte) 1);
        Arrays.fill(keyB, (byte) 2);
        var encryption = new EncryptionService();
        var sender = new SessionKeys(keyA, keyB);
        var receiver = new SessionKeys(keyB, keyA);
        byte[] plain = ByteBuffer.allocate(9).putLong(now).put((byte) 1).array();
        byte[] cipher = encryption.encrypt(sender, "typing:request", a, b, plain);
        var payload = new TypingPayload(cipher);
        assertTrue(Arrays.equals(plain, encryption.decrypt(receiver, "typing:request", a, b, payload.ciphertext())),
                "typing decryption");
        assertThrows(GeneralSecurityException.class,
                () -> encryption.decrypt(receiver, "request", a, b, payload.ciphertext()));
        assertThrows(GeneralSecurityException.class,
                () -> encryption.decrypt(receiver, "typing:request", b, a, payload.ciphertext()));
        cipher[30] ^= 1;
        assertThrows(GeneralSecurityException.class,
                () -> encryption.decrypt(receiver, "typing:request", a, b, cipher));
    }
}
