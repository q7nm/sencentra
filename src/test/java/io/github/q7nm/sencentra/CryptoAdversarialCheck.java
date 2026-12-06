package io.github.q7nm.sencentra;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.FrameCodec;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.payload.messaging.DataPayload;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.protocol.payload.handshake.HelloPayload;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.session.AuthService;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.session.HelloService;
import io.github.q7nm.sencentra.security.session.KeyAgreementService;
import io.github.q7nm.sencentra.security.session.KeyConfirmationService;
import io.github.q7nm.sencentra.security.offline.OfflineEncryptionService;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

public final class CryptoAdversarialCheck {

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    @FunctionalInterface
    interface Attempt {

        void run() throws Exception;
    }

    private static void reject(Attempt action) throws Exception {
        try {
            action.run();
            throw new AssertionError("Invalid input accepted");
        } catch (GeneralSecurityException | IllegalArgumentException | CharacterCodingException expected) {
        }
    }

    private static NodeIdentity identity() throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return new NodeIdentity(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(key.getPublic().getEncoded())),
                key);
    }

    private static void checkJsonDecoding() throws Exception {
        var mapper = JsonDecoding.createMapper();
        byte[] valid = "\"value\"".getBytes(StandardCharsets.UTF_8);
        byte[] absent = "null".getBytes(StandardCharsets.UTF_8);
        check("value".equals(JsonDecoding.read(mapper, valid, String.class)), "JSON value decoding");
        check("value".equals(JsonDecoding.tree(mapper, mapper.readTree(valid), String.class)),
                "JSON tree decoding");
        reject(() -> JsonDecoding.tree(mapper, mapper.readTree(absent), String.class));
        try {
            JsonDecoding.read(mapper, absent, String.class);
            throw new AssertionError("Null JSON value accepted");
        } catch (IOException expected) {
            check("Null JSON value".equals(expected.getMessage()), "Unexpected JSON rejection");
        }
    }

    public static void main(String[] args) throws Exception {
        checkJsonDecoding();
        var a = identity();
        var b = identity();
        var c = identity();
        String id = UUID.randomUUID().toString(), other = UUID.randomUUID().toString();
        byte[] text = MessageContent.forwarded("проверка 🌐").encode();
        var hello = new HelloService();
        var hA = hello.createHello(a);
        var hB = hello.createHello(b);
        var vA = hello.verifyHello(hA.payload());
        var vB = hello.verifyHello(hB.payload());
        var auth = new AuthService();
        var proof = auth.createAuth(a, hA.payload(), vB);
        auth.verifyAuth(proof, vA, hB.payload());
        var fresh = hello.createHello(b);
        reject(() -> auth.verifyAuth(proof, vA, fresh.payload()));
        reject(() -> hello.verifyHello(
                new HelloPayload(c.nodeId(), hA.payload().publicKey(), hA.payload().nonce(),
                        hA.payload().ephemeralPublicKey())));
        var agreement = new KeyAgreementService();
        var kA = agreement.deriveKeys(hA, vB);
        var kB = agreement.deriveKeys(hB, vA);
        check(Arrays.equals(kA.sendKey(), kB.receiveKey()) && Arrays.equals(kB.sendKey(), kA.receiveKey())
                && !Arrays.equals(kA.sendKey(), kA.receiveKey()), "Directional key agreement");
        byte[] exposed = kA.sendKey();
        Arrays.fill(exposed, (byte) 0);
        check(Arrays.equals(kA.sendKey(), kB.receiveKey()), "Session key mutable");
        var confirmation = new KeyConfirmationService();
        var phase = KeyConfirmationService.Phase.INITIATOR;
        byte[] tag = confirmation.createSendConfirmation(kA, id, a.nodeId(), b.nodeId(), phase);
        check(confirmation.verifyReceiveConfirmation(kB, id, a.nodeId(), b.nodeId(), phase, tag),
                "Key confirmation");
        check(!confirmation.verifyReceiveConfirmation(kB, other, a.nodeId(), b.nodeId(), phase, tag)
                && !confirmation.verifyReceiveConfirmation(kB, id, a.nodeId(), b.nodeId(),
                        KeyConfirmationService.Phase.RESPONDER, tag),
                "Confirmation context substitution");
        var crypto = new EncryptionService();
        byte[] encrypted = crypto.encrypt(kA, id, a.nodeId(), b.nodeId(), text);
        check(encrypted[0] == 1, "Session ciphertext format is not v1");
        byte[] obsoleteSession = encrypted.clone();
        obsoleteSession[0] = 2;
        reject(() -> crypto.decrypt(kB, id, a.nodeId(), b.nodeId(), obsoleteSession));
        check(Arrays.equals(text, crypto.decrypt(kB, id, a.nodeId(), b.nodeId(), encrypted)),
                "Session plaintext");
        check(!Arrays.equals(encrypted, crypto.encrypt(kA, id, a.nodeId(), b.nodeId(), text)), "Nonce reuse");
        reject(() -> crypto.decrypt(kB, other, a.nodeId(), b.nodeId(), encrypted));
        reject(() -> crypto.decrypt(kB, id, c.nodeId(), b.nodeId(), encrypted));
        reject(() -> crypto.decrypt(kB, id, a.nodeId(), c.nodeId(), encrypted));
        reject(() -> crypto.decrypt(kA, id, a.nodeId(), b.nodeId(), encrypted));
        for (int i = 0; i < encrypted.length; i++) {
            byte[] altered = encrypted.clone();
            altered[i] ^= 1;
            reject(() -> crypto.decrypt(kB, id, a.nodeId(), b.nodeId(), altered));
        }
        var nextA = hello.createHello(a);
        var nextB = hello.createHello(b);
        var nextReceive = agreement.deriveKeys(nextB, hello.verifyHello(nextA.payload()));
        check(!Arrays.equals(kB.receiveKey(), nextReceive.receiveKey()), "Fresh agreement reused receive key");
        reject(() -> crypto.decrypt(nextReceive, id, a.nodeId(), b.nodeId(), encrypted));
        var signatures = new MessageSignatureService();
        byte[] signature = signatures.sign(a.keyPair().getPrivate(), id, a.nodeId(), b.nodeId(), encrypted);
        check(signatures.verify(a.keyPair().getPublic(), id, a.nodeId(), b.nodeId(), encrypted, signature),
                "Valid message signature");
        check(!signatures.verify(c.keyPair().getPublic(), id, a.nodeId(), b.nodeId(), encrypted, signature)
                && !signatures.verify(a.keyPair().getPublic(), other, a.nodeId(), b.nodeId(), encrypted,
                        signature)
                && !signatures.verify(a.keyPair().getPublic(), id, a.nodeId(), c.nodeId(), encrypted,
                        signature)
                && !signatures.verify(a.keyPair().getPublic(), id, a.nodeId(), b.nodeId(), encrypted,
                        new byte[63]),
                "Signature context");
        byte[] changed = encrypted.clone();
        changed[changed.length - 1] ^= 1;
        check(!signatures.verify(a.keyPair().getPublic(), id, a.nodeId(), b.nodeId(), changed, signature),
                "Ciphertext signature");
        byte[] ack = signatures.signDeliveryAck(b.keyPair().getPrivate(), id, b.nodeId(), a.nodeId());
        check(signatures.verifyDeliveryAck(b.keyPair().getPublic(), id, b.nodeId(), a.nodeId(), ack)
                && !signatures.verifyDeliveryAck(b.keyPair().getPublic(), other, b.nodeId(), a.nodeId(),
                        ack)
                && !signatures.verify(a.keyPair().getPublic(), id, a.nodeId(), b.nodeId(), encrypted,
                        ack),
                "Acknowledgement context");
        var mapper = JsonDecoding.createMapper();
        var packet = new Packet(PacketType.DATA, a.nodeId(), b.nodeId(), id, 1,
                List.of(a.nodeId(), b.nodeId()), 0,
                mapper.valueToTree(new DataPayload(id, encrypted, signature)));
        var frame = new FrameCodec(new NetworkStatistics());
        var wire = mapper.readTree(frame.encodePayload(packet));
        check(wire.path("sourceId").asString().equals(a.nodeId())
                && wire.path("destinationId").asString().equals(b.nodeId())
                && wire.path("requestId").asString().equals(id)
                && wire.path("type").asString().equals("DATA")
                && wire.path("path").get(0).asString().equals(a.nodeId())
                && wire.path("path").get(1).asString().equals(b.nodeId())
                && wire.path("ttl").asInt() == 1 && wire.path("hopIndex").asInt() == 0,
                "Current transport metadata visibility changed");
        var wireData = JsonDecoding.tree(mapper, wire.path("payload"), DataPayload.class);
        check(wireData.messageId().equals(id) && Arrays.equals(wireData.encryptedPayload(), encrypted)
                && Arrays.equals(wireData.signature(), signature), "Frame changed protected message payload");
        byte[] historyKey = new byte[32];
        new SecureRandom().nextBytes(historyKey);
        try (var history = new HistoryEncryptionService(historyKey)) {
            byte[] sealed = history.encrypt(text, id, a.nodeId(), b.nodeId());
            check(sealed[0] == 1, "History ciphertext format is not v1");
            byte[] obsoleteHistory = sealed.clone();
            obsoleteHistory[0] = 2;
            reject(() -> history.decrypt(obsoleteHistory, id, a.nodeId(), b.nodeId()));
            check(Arrays.equals(history.decrypt(sealed, id, a.nodeId(), b.nodeId()), text),
                    "History plaintext");
            reject(() -> history.decrypt(sealed, other, a.nodeId(), b.nodeId()));
            reject(() -> history.decrypt(sealed, id, b.nodeId(), a.nodeId()));
            sealed[sealed.length - 1] ^= 1;
            reject(() -> history.decrypt(sealed, id, a.nodeId(), b.nodeId()));
            reject(() -> history.decrypt(encrypted, id, a.nodeId(), b.nodeId()));
        } finally {
            Arrays.fill(historyKey, (byte) 0);
        }
        check(MessageContent.decode(text).forwarded(), "Forwarded codec");
        reject(() -> new MessageContent("\uD800", null).encode());
        reject(() -> MessageContent.decode(new byte[] { (byte) 255, 'S', 'P', 0, (byte) 0xc0, (byte) 0x80 }));
        reject(() -> MessageContent.decode(new byte[] { (byte) 255, 'S', 'P', 99, 1 }));
        reject(() -> MessageContent.readReceipt(id).validateFor(id));
        byte[] receipt = MessageContent.readReceipt(id).encode();
        reject(() -> MessageContent.decode(Arrays.copyOf(receipt, receipt.length + 1)));
        for (int i = 0; i < receipt.length; i++) {
            byte[] truncated = Arrays.copyOf(receipt, i);
            reject(() -> MessageContent.decode(truncated));
        }

        Path root = Files.createTempDirectory("sencentra-crypto-adversarial-");
        char[] password = "crypto-test-password".toCharArray();
        try (var vaultA = new VaultManager(root.resolve("a.bin"));
                var vaultB = new VaultManager(root.resolve("b.bin"))) {
            vaultA.create(password);
            vaultB.create(password);
            var sender = new OfflineEncryptionService(a, vaultA);
            var receiver = new OfflineEncryptionService(b, vaultB);
            var bundle = receiver.publicBundle();
            reject(() -> OfflineEncryptionService.verifyBundle(bundle, c.nodeId()));
            var envelope = sender.encrypt(id, b.nodeId(), System.currentTimeMillis(), text, bundle);
            check(Arrays.equals(receiver.decrypt(envelope), text), "HPKE plaintext");
            reject(() -> sender.decrypt(envelope));
            reject(() -> receiver
                    .decrypt(new OfflineEncryptionService.Envelope(other, envelope.sourceId(),
                            envelope.destinationId(),
                            envelope.createdAt(), envelope.senderIdentityKey(),
                            envelope.recipientKeyId(),
                            envelope.encapsulation(), envelope.ciphertext(),
                            envelope.signature())));
            reject(() -> receiver
                    .decrypt(new OfflineEncryptionService.Envelope(id, envelope.sourceId(),
                            envelope.destinationId(),
                            envelope.createdAt() + 1, envelope.senderIdentityKey(),
                            envelope.recipientKeyId(),
                            envelope.encapsulation(), envelope.ciphertext(),
                            envelope.signature())));
            byte[] corrupt = envelope.ciphertext();
            corrupt[0] ^= 1;
            reject(() -> receiver
                    .decrypt(new OfflineEncryptionService.Envelope(id, envelope.sourceId(),
                            envelope.destinationId(),
                            envelope.createdAt(), envelope.senderIdentityKey(),
                            envelope.recipientKeyId(),
                            envelope.encapsulation(), corrupt, envelope.signature())));
            check(Arrays.equals(receiver.decrypt(envelope), text), "Envelope array mutated");
            var secondEnvelope = sender.encrypt(other, b.nodeId(), System.currentTimeMillis(), text, bundle);
            check(!Arrays.equals(envelope.encapsulation(), secondEnvelope.encapsulation()),
                    "Independent HPKE encapsulations reused");
            var wrongVault = new OfflineEncryptionService(b, vaultA);
            reject(() -> wrongVault.decrypt(envelope));
            vaultB.lock();
            try {
                receiver.decrypt(envelope);
                throw new AssertionError("Locked vault allowed offline decryption");
            } catch (IllegalStateException expected) {
                check("Vault is locked".equals(expected.getMessage()), "Unexpected locked vault failure");
            }
            try (var reopened = new VaultManager(root.resolve("b.bin"))) {
                reopened.unlock(password);
                var restored = new OfflineEncryptionService(b, reopened);
                var restoredBundle = restored.publicBundle();
                check(Arrays.equals(bundle.encryptionKey(), restoredBundle.encryptionKey()),
                        "Persistent HPKE recipient key changed");
                check(Arrays.equals(restored.decrypt(envelope), text)
                        && Arrays.equals(restored.decrypt(secondEnvelope), text),
                        "Historical HPKE envelopes no longer decrypt with restored key");
            }
        } finally {
            Arrays.fill(password, '\0');
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(p);
            }
        }
        System.out.println(
                "Sencentra adversarial identity, handshake, AEAD, signature, HPKE and message codec checks passed");
    }
}
