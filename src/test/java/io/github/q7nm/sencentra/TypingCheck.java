package io.github.q7nm.sencentra;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import io.github.q7nm.sencentra.messaging.typing.TypingState;
import io.github.q7nm.sencentra.protocol.payload.messaging.TypingPayload;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.session.SessionKeys;

public final class TypingCheck {

    public static void main(String[] args) throws Exception {
        String a = "a".repeat(64);
        String b = "b".repeat(64);
        long now = 100_000;
        var state = new TypingState();
        check(state.receive(a, now, true, now), "start missing");
        check(state.activePeers(now).contains(a), "start not active");
        check(!state.receive(a, now, false, now + 1), "replay accepted");
        check(!state.receive(a, now + 2000, true, now + 2000), "refresh emitted duplicate event");
        check(state.activePeers(now + 6000).contains(a), "refresh did not extend expiry");
        check(state.receive(a, now + 3000, false, now + 3000), "stop missing");
        check(!state.receive(a, now + 2500, true, now + 3001), "out-of-order start accepted");
        check(state.activePeers(now + 3001).isEmpty(), "stop lost");
        check(!state.receive(a, now, true, now + 6000), "expired signal accepted");
        check(!state.receive(a, now + 9000, true, now + 6000), "future signal accepted");
        check(state.receive(b, now + 6000, true, now + 6000), "second peer start missing");
        check(state.expire(now + 12000), "expiry event missing");
        check(state.activePeers(now + 12000).isEmpty(), "expiry failed");
        check(state.receive(b, now + 13000, true, now + 13000), "restart missing");
        check(state.clearPeer(b), "disconnect did not clear");
        check(!state.receive(b, now + 13000, true, now + 13001), "disconnect replay accepted");
        check(state.activePeers(now + 13001).isEmpty(), "disconnect state active");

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
        check(Arrays.equals(plain, encryption.decrypt(receiver, "typing:request", a, b, payload.ciphertext())),
                "typing decryption");
        reject(() -> encryption.decrypt(receiver, "request", a, b, payload.ciphertext()));
        reject(() -> encryption.decrypt(receiver, "typing:request", b, a, payload.ciphertext()));
        cipher[30] ^= 1;
        reject(() -> encryption.decrypt(receiver, "typing:request", a, b, cipher));
        System.out.println("Sencentra typing component checks passed");
    }

    private static void check(boolean condition, String reason) {
        if (!condition)
            throw new AssertionError(reason);
    }

    private static void reject(Action action) throws Exception {
        try {
            action.run();
        } catch (GeneralSecurityException expected) {
            return;
        }
        throw new AssertionError("Invalid typing ciphertext accepted");
    }

    @FunctionalInterface
    private interface Action {

        void run() throws Exception;
    }
}
