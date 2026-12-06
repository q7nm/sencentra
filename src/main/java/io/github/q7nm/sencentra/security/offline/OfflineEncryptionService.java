package io.github.q7nm.sencentra.security.offline;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.security.vault.VaultManager;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.hpke.HPKE;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

public final class OfflineEncryptionService {

    public static final int MAX_PLAINTEXT_BYTES = 512 * 1024;
    private static final int KEY_BYTES = 32;
    private static final int TAG_BYTES = 16;
    private static final byte[] INFO = "SENCENTRA-OFFLINE-HPKE-V1".getBytes(StandardCharsets.UTF_8);

    public record PublicBundle(String nodeId, byte[] identityKey, byte[] encryptionKey,
            byte[] signature) {

        public PublicBundle {
            validateNodeId(nodeId);
            identityKey = copy(identityKey, 1, 256);
            encryptionKey = copy(encryptionKey, KEY_BYTES, KEY_BYTES);
            signature = copy(signature, 64, 64);
        }

        @Override
        public byte[] identityKey() {
            return identityKey.clone();
        }

        @Override
        public byte[] encryptionKey() {
            return encryptionKey.clone();
        }

        @Override
        public byte[] signature() {
            return signature.clone();
        }
    }

    public record Envelope(String messageId, String sourceId, String destinationId,
            long createdAt, byte[] senderIdentityKey, byte[] recipientKeyId,
            byte[] encapsulation, byte[] ciphertext, byte[] signature) {

        public Envelope {
            validateMessageId(messageId);
            validateNodeId(sourceId);
            validateNodeId(destinationId);
            if (sourceId.equals(destinationId) || createdAt <= 0) {
                throw new IllegalArgumentException("Invalid offline envelope metadata");
            }
            senderIdentityKey = copy(senderIdentityKey, 1, 256);
            recipientKeyId = copy(recipientKeyId, KEY_BYTES, KEY_BYTES);
            encapsulation = copy(encapsulation, KEY_BYTES, KEY_BYTES);
            ciphertext = copy(ciphertext, TAG_BYTES + 1, MAX_PLAINTEXT_BYTES + TAG_BYTES);
            signature = copy(signature, 64, 64);
        }

        @Override
        public byte[] senderIdentityKey() {
            return senderIdentityKey.clone();
        }

        @Override
        public byte[] recipientKeyId() {
            return recipientKeyId.clone();
        }

        @Override
        public byte[] encapsulation() {
            return encapsulation.clone();
        }

        @Override
        public byte[] ciphertext() {
            return ciphertext.clone();
        }

        @Override
        public byte[] signature() {
            return signature.clone();
        }
    }

    private final NodeIdentity identity;
    private final VaultManager vault;

    public OfflineEncryptionService(NodeIdentity identity, VaultManager vault) {
        this.identity = Objects.requireNonNull(identity);
        this.vault = Objects.requireNonNull(vault);
        validateNodeId(identity.nodeId());
    }

    public PublicBundle publicBundle() throws GeneralSecurityException, IOException {
        HPKE hpke = newHpke();
        byte[] identityKey = identity.keyPair().getPublic().getEncoded();
        byte[] encryptionKey = hpke.serializePublicKey(localKeyPair(hpke).getPublic());
        return new PublicBundle(identity.nodeId(), identityKey, encryptionKey,
                sign(bundleData(identity.nodeId(), identityKey, encryptionKey)));
    }

    public static void verifyBundle(PublicBundle bundle, String expectedNodeId)
            throws GeneralSecurityException, IOException {
        Objects.requireNonNull(bundle);
        validateNodeId(expectedNodeId);
        if (!expectedNodeId.equals(bundle.nodeId())) {
            throw new GeneralSecurityException("Offline key belongs to another node");
        }
        PublicKey identityKey = decodeIdentity(bundle.nodeId(), bundle.identityKey());
        if (!verify(identityKey, bundleData(bundle.nodeId(), bundle.identityKey(),
                bundle.encryptionKey()), bundle.signature())) {
            throw new GeneralSecurityException("Invalid offline key signature");
        }
        newHpke().deserializePublicKey(bundle.encryptionKey());
    }

    public Envelope encrypt(String messageId, String destinationId, long createdAt,
            byte[] plaintext, PublicBundle recipient)
            throws GeneralSecurityException, IOException {
        validateMessageId(messageId);
        verifyBundle(recipient, destinationId);
        if (identity.nodeId().equals(destinationId) || createdAt <= 0 || plaintext == null
                || plaintext.length == 0 || plaintext.length > MAX_PLAINTEXT_BYTES) {
            throw new IllegalArgumentException("Invalid offline plaintext or metadata");
        }
        byte[] senderKey = identity.keyPair().getPublic().getEncoded();
        byte[] keyId = hash(recipient.encryptionKey());
        byte[] aad = metadata(messageId, identity.nodeId(), destinationId, createdAt, senderKey, keyId);
        HPKE hpke = newHpke();
        try {
            var context = hpke.setupBaseS(hpke.deserializePublicKey(recipient.encryptionKey()), INFO);
            byte[] encapsulation = context.getEncapsulation();
            byte[] ciphertext = context.seal(aad, plaintext);
            return new Envelope(messageId, identity.nodeId(), destinationId, createdAt,
                    senderKey, keyId, encapsulation, ciphertext,
                    sign(envelopeData(aad, encapsulation, ciphertext)));
        } catch (InvalidCipherTextException | IllegalArgumentException exception) {
            throw new GeneralSecurityException("Offline encryption failed", exception);
        }
    }

    public byte[] decrypt(Envelope envelope) throws GeneralSecurityException, IOException {
        Objects.requireNonNull(envelope);
        if (!identity.nodeId().equals(envelope.destinationId())) {
            throw new GeneralSecurityException("Offline envelope addressed to another node");
        }
        PublicKey sender = decodeIdentity(envelope.sourceId(), envelope.senderIdentityKey());
        byte[] aad = metadata(envelope.messageId(), envelope.sourceId(), envelope.destinationId(),
                envelope.createdAt(), envelope.senderIdentityKey(), envelope.recipientKeyId());
        byte[] encapsulation = envelope.encapsulation();
        byte[] ciphertext = envelope.ciphertext();
        if (!verify(sender, envelopeData(aad, encapsulation, ciphertext), envelope.signature())) {
            throw new GeneralSecurityException("Invalid offline envelope signature");
        }
        HPKE hpke = newHpke();
        var keyPair = localKeyPair(hpke);
        if (!MessageDigest.isEqual(envelope.recipientKeyId(),
                hash(hpke.serializePublicKey(keyPair.getPublic())))) {
            throw new GeneralSecurityException("Unknown offline recipient key");
        }
        try {
            return hpke.setupBaseR(encapsulation, keyPair, INFO).open(aad, ciphertext);
        } catch (InvalidCipherTextException | IllegalArgumentException exception) {
            throw new GeneralSecurityException("Offline decryption failed", exception);
        }
    }

    private AsymmetricCipherKeyPair localKeyPair(HPKE hpke) throws GeneralSecurityException {
        byte[] seed = vault.deriveKey("offline-hpke-v1");
        try {
            return hpke.deriveKeyPair(seed);
        } finally {
            Arrays.fill(seed, (byte) 0);
        }
    }

    private static HPKE newHpke() {
        return new HPKE(HPKE.mode_base, HPKE.kem_X25519_SHA256,
                HPKE.kdf_HKDF_SHA256, HPKE.aead_AES_GCM256);
    }

    private byte[] sign(byte[] data) throws GeneralSecurityException {
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(identity.keyPair().getPrivate());
        signer.update(data);
        return signer.sign();
    }

    private static boolean verify(PublicKey key, byte[] data, byte[] signature)
            throws GeneralSecurityException {
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(data);
        return verifier.verify(signature);
    }

    private static PublicKey decodeIdentity(String nodeId, byte[] encoded)
            throws GeneralSecurityException {
        PublicKey key = KeyFactory.getInstance("Ed25519")
                .generatePublic(new X509EncodedKeySpec(encoded));
        if (!Arrays.equals(encoded, key.getEncoded())
                || !nodeId.equals(HexFormat.of().formatHex(hash(encoded)))) {
            throw new GeneralSecurityException("Offline identity does not match node ID");
        }
        return key;
    }

    private static byte[] hash(byte[] data) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static byte[] bundleData(String nodeId, byte[] identityKey, byte[] encryptionKey)
            throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SENCENTRA-OFFLINE-KEY-V1");
            out.writeUTF(nodeId);
            writeBytes(out, identityKey);
            writeBytes(out, encryptionKey);
        }
        return buffer.toByteArray();
    }

    private static byte[] metadata(String messageId, String sourceId, String destinationId,
            long createdAt, byte[] senderKey, byte[] recipientKeyId) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SENCENTRA-OFFLINE-METADATA-V1");
            out.writeUTF(messageId);
            out.writeUTF(sourceId);
            out.writeUTF(destinationId);
            out.writeLong(createdAt);
            writeBytes(out, senderKey);
            writeBytes(out, recipientKeyId);
        }
        return buffer.toByteArray();
    }

    private static byte[] envelopeData(byte[] aad, byte[] encapsulation, byte[] ciphertext)
            throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SENCENTRA-OFFLINE-ENVELOPE-V1");
            writeBytes(out, aad);
            writeBytes(out, encapsulation);
            writeBytes(out, ciphertext);
        }
        return buffer.toByteArray();
    }

    private static void writeBytes(DataOutputStream out, byte[] data) throws IOException {
        out.writeInt(data.length);
        out.write(data);
    }

    private static byte[] copy(byte[] data, int min, int max) {
        if (data == null || data.length < min || data.length > max) {
            throw new IllegalArgumentException("Invalid offline field length");
        }
        return data.clone();
    }

    private static void validateNodeId(String nodeId) {
        if (nodeId == null || !NodeIdentity.isCanonicalId(nodeId)) {
            throw new IllegalArgumentException("Invalid offline node ID");
        }
    }

    private static void validateMessageId(String messageId) {
        if (messageId == null || !CanonicalUuid.matchesParsed(messageId)) {
            throw new IllegalArgumentException("Invalid offline message ID");
        }
    }
}
