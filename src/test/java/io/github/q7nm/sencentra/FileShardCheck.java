package io.github.q7nm.sencentra;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.offline.FileShardHeader;
import io.github.q7nm.sencentra.files.offline.FileShardHeader.Range;
import io.github.q7nm.sencentra.files.offline.FileShardReceipt;
import io.github.q7nm.sencentra.identity.NodeIdentity;

public final class FileShardCheck {

    public static void main(String[] args) throws Exception {
        var sender = identity();
        var recipient = identity();
        var relay = identity();
        var otherRelay = identity();
        long now = System.currentTimeMillis();
        long expiry = now + FileShardHeader.DEFAULT_RETENTION;
        var manifest = new FileManifest(id(), sender.nodeId(), recipient.nodeId(), now, "private.txt", "text/plain",
                2L * FileManifest.CHUNK_BYTES + 7, "a".repeat(64));
        var range = new Range(manifest.size(), 1, 2);
        require(range.ciphertextBytes() == FileManifest.CHUNK_BYTES + 7 + 2 * FileManifest.CHUNK_OVERHEAD,
                "tail geometry");
        require(range.objectBytes() == FileShardHeader.ENCODED_BYTES + range.ciphertextBytes(), "exact quota");
        require(range.objectChunks() == 3, "header storage index");
        var maximum = new Range(FileManifest.MAX_FILE_BYTES, 0, 16);
        require(maximum.objectBytes() == 304 + 16L * (FileManifest.CHUNK_BYTES + FileManifest.CHUNK_OVERHEAD),
                "max shard geometry");
        reject(IllegalArgumentException.class, () -> new Range(0, 0, 1));
        reject(IllegalArgumentException.class, () -> new Range(manifest.size(), 0, 0));
        reject(IllegalArgumentException.class, () -> new Range(manifest.size(), 2, 2));
        reject(IllegalArgumentException.class, () -> new Range(FileManifest.MAX_FILE_BYTES, 0, 17));
        reject(IllegalArgumentException.class, () -> new Range(FileManifest.MAX_FILE_BYTES, Integer.MAX_VALUE, 2));
        reject(IllegalArgumentException.class, () -> new Range(FileManifest.MAX_FILE_BYTES + 1, 0, 1));

        byte[] key = FileChunkCipher.generateKey();
        byte[] first, tail;
        try (var cipher = new FileChunkCipher(manifest, key)) {
            first = cipher.encrypt(1, new byte[manifest.plaintextBytes(1)]);
            tail = cipher.encrypt(2, new byte[7]);
            require(Arrays.equals(cipher.decrypt(2, tail), new byte[7]), "ciphertext usable by receiver");
        } finally {
            Arrays.fill(key, (byte) 0);
        }

        var digest = new FileShardHeader.Digest(range);
        reject(IllegalArgumentException.class, () -> digest.add(2, tail));
        reject(IllegalArgumentException.class, () -> digest.add(1, tail));
        reject(IllegalStateException.class, digest::finish);
        digest.add(1, first);
        reject(IllegalArgumentException.class, () -> digest.add(1, first));
        digest.add(2, tail);
        byte[] hash = digest.finish();
        reject(IllegalStateException.class, digest::finish);

        String reservation = id();
        var header = FileShardHeader.create(sender, manifest, reservation, relay.nodeId(), range, now, expiry, hash);
        byte[] encoded = header.encode();
        require(encoded.length == 304, "header length");
        var decoded = FileShardHeader.decode(encoded);
        decoded.verifyFor(manifest, relay.nodeId(), reservation, now);
        require(Arrays.equals(encoded, decoded.encode()), "canonical header");
        require(decoded.matchesObject(range.objectBytes(), 3), "reservation geometry");
        require(!decoded.matchesObject(range.objectBytes() + 1, 3) && !decoded.matchesObject(range.objectBytes(), 2),
                "reservation mismatch");
        require(!new String(encoded, StandardCharsets.ISO_8859_1).contains("private.txt"), "filename exposed");
        hash[0] ^= 1;
        decoded.ciphertextHash()[0] ^= 1;
        decoded.signature()[0] ^= 1;
        decoded.senderKey()[0] ^= 1;
        decoded.verify();
        var actual = new FileShardHeader.Digest(range);
        actual.add(1, first);
        actual.add(2, tail);
        require(actual.verifies(decoded), "streaming hash verification");
        var changed = new FileShardHeader.Digest(range);
        byte[] broken = first.clone();
        broken[broken.length - 1] ^= 1;
        changed.add(1, broken);
        changed.add(2, tail);
        require(!changed.verifies(decoded), "changed ciphertext accepted");
        reject(GeneralSecurityException.class,
                () -> decoded.verifyFor(manifest, otherRelay.nodeId(), reservation, now));
        reject(GeneralSecurityException.class, () -> decoded.verifyFor(manifest, relay.nodeId(), id(), now));
        reject(GeneralSecurityException.class, () -> decoded.verifyFor(manifest, relay.nodeId(), reservation, expiry));
        reject(GeneralSecurityException.class,
                () -> decoded.verifyFor(manifest, relay.nodeId(), reservation, now - TimeUnit.MINUTES.toMillis(6)));
        reject(GeneralSecurityException.class, () -> FileShardHeader.create(relay, manifest, reservation,
                otherRelay.nodeId(), range, now, expiry, hash));
        reject(IllegalArgumentException.class, () -> FileShardHeader.create(sender, manifest, reservation,
                relay.nodeId(), range, now, now + FileShardHeader.MAX_RETENTION + 1, hash));
        reject(IOException.class, () -> FileShardHeader.decode(Arrays.copyOf(encoded, encoded.length + 1)));
        reject(IOException.class, () -> FileShardHeader.decode(Arrays.copyOf(encoded, encoded.length - 1)));
        for (int position : new int[] { 4, 20, 36, 68, 100, 156, 164, 196, 240, 303 }) {
            byte[] mutation = encoded.clone();
            mutation[position] ^= 1;
            try {
                FileShardHeader.decode(mutation).verify();
                throw new AssertionError("Tampered header accepted at " + position);
            } catch (IOException | GeneralSecurityException expected) {
            }
        }

        var receipt = FileShardReceipt.create(recipient, decoded);
        var roundTrip = FileShardReceipt.decode(receipt.encode());
        roundTrip.verify();
        require(Arrays.equals(roundTrip.header().encode(), header.encode()), "Receipt changed the signed header");
        require(receipt.encode().length == 416, "receipt length");
        roundTrip.signature()[0] ^= 1;
        roundTrip.recipientKey()[0] ^= 1;
        roundTrip.verify();
        var replica = FileShardHeader.create(sender, manifest, id(), otherRelay.nodeId(), range, now, expiry,
                header.ciphertextHash());
        var wrongShard = new FileShardReceipt(replica, roundTrip.recipientKey(), roundTrip.signature());
        reject(GeneralSecurityException.class, wrongShard::verify);
        reject(GeneralSecurityException.class, () -> FileShardReceipt.create(sender, decoded));
        var forged = new FileShardReceipt(decoded, relay.keyPair().getPublic().getEncoded(), receipt.signature());
        reject(GeneralSecurityException.class, forged::verify);
        byte[] badReceipt = receipt.encode();
        badReceipt[badReceipt.length - 1] ^= 1;
        reject(GeneralSecurityException.class, () -> FileShardReceipt.decode(badReceipt).verify());
        reject(IOException.class, () -> FileShardReceipt.decode(Arrays.copyOf(receipt.encode(), 415)));
        reject(IOException.class, () -> FileShardReceipt.decode(Arrays.copyOf(receipt.encode(), 417)));
        System.out.println("Sencentra authenticated offline file shard and receipt checks passed");
    }

    private static NodeIdentity identity() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return new NodeIdentity(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pair.getPublic().getEncoded())),
                pair);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static void require(boolean value, String reason) {
        if (!value)
            throw new AssertionError(reason);
    }

    private static void reject(Class<? extends Exception> expected, Action action) throws Exception {
        try {
            action.run();
        } catch (Exception exception) {
            if (expected.isInstance(exception))
                return;
            throw exception;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }

    @FunctionalInterface
    private interface Action {

        void run() throws Exception;
    }
}
