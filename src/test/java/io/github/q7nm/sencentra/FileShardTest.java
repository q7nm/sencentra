package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.shard.FileShardHeader;
import io.github.q7nm.sencentra.files.shard.FileShardHeader.Range;
import io.github.q7nm.sencentra.files.shard.FileShardReceipt;
import io.github.q7nm.sencentra.identity.NodeIdentity;

@Tag("unit")
@Tag("file-shard")
@Timeout(180)
final class FileShardTest {

    @Test
    void authenticatesShardsAndReceipts() throws Exception {
        var sender = identity();
        var recipient = identity();
        var relay = identity();
        var otherRelay = identity();
        long now = System.currentTimeMillis();
        long expiry = now + FileShardHeader.DEFAULT_RETENTION;
        var manifest = new FileManifest(id(), sender.nodeId(), recipient.nodeId(), now, "private.txt", "text/plain",
                2L * FileManifest.CHUNK_BYTES + 7, "a".repeat(64));
        var range = new Range(manifest.size(), 1, 2);
        assertTrue(range.ciphertextBytes() == FileManifest.CHUNK_BYTES + 7 + 2 * FileManifest.CHUNK_OVERHEAD,
                "tail geometry");
        assertTrue(range.objectBytes() == FileShardHeader.ENCODED_BYTES + range.ciphertextBytes(), "exact quota");
        assertTrue(range.objectChunks() == 3, "header storage index");
        var maximum = new Range(FileManifest.MAX_FILE_BYTES, 0, 16);
        assertTrue(maximum.objectBytes() == 304 + 16L * (FileManifest.CHUNK_BYTES + FileManifest.CHUNK_OVERHEAD),
                "max shard geometry");
        assertThrows(IllegalArgumentException.class, () -> new Range(0, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Range(manifest.size(), 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new Range(manifest.size(), 2, 2));
        assertThrows(IllegalArgumentException.class, () -> new Range(FileManifest.MAX_FILE_BYTES, 0, 17));
        assertThrows(IllegalArgumentException.class,
                () -> new Range(FileManifest.MAX_FILE_BYTES, Integer.MAX_VALUE, 2));
        assertThrows(IllegalArgumentException.class, () -> new Range(FileManifest.MAX_FILE_BYTES + 1, 0, 1));

        byte[] key = FileChunkCipher.generateKey();
        byte[] first, tail;
        try (var cipher = new FileChunkCipher(manifest, key)) {
            first = cipher.encrypt(1, new byte[manifest.plaintextBytes(1)]);
            tail = cipher.encrypt(2, new byte[7]);
            assertTrue(Arrays.equals(cipher.decrypt(2, tail), new byte[7]), "ciphertext usable by receiver");
        } finally {
            Arrays.fill(key, (byte) 0);
        }

        var digest = new FileShardHeader.Digest(range);
        assertThrows(IllegalArgumentException.class, () -> digest.add(2, tail));
        assertThrows(IllegalArgumentException.class, () -> digest.add(1, tail));
        assertThrows(IllegalStateException.class, digest::finish);
        digest.add(1, first);
        assertThrows(IllegalArgumentException.class, () -> digest.add(1, first));
        digest.add(2, tail);
        byte[] hash = digest.finish();
        assertThrows(IllegalStateException.class, digest::finish);

        String reservation = id();
        var header = FileShardHeader.create(sender, manifest, reservation, relay.nodeId(), range, now, expiry, hash);
        byte[] encoded = header.encode();
        assertTrue(encoded.length == 304, "header length");
        var decoded = FileShardHeader.decode(encoded);
        decoded.verifyFor(manifest, relay.nodeId(), reservation, now);
        assertTrue(Arrays.equals(encoded, decoded.encode()), "canonical header");
        assertTrue(decoded.matchesObject(range.objectBytes(), 3), "reservation geometry");
        assertTrue(!decoded.matchesObject(range.objectBytes() + 1, 3) && !decoded.matchesObject(range.objectBytes(), 2),
                "reservation mismatch");
        assertTrue(!new String(encoded, StandardCharsets.ISO_8859_1).contains("private.txt"), "filename exposed");
        hash[0] ^= 1;
        decoded.ciphertextHash()[0] ^= 1;
        decoded.signature()[0] ^= 1;
        decoded.senderKey()[0] ^= 1;
        decoded.verify();
        var actual = new FileShardHeader.Digest(range);
        actual.add(1, first);
        actual.add(2, tail);
        assertTrue(actual.verifies(decoded), "streaming hash verification");
        var changed = new FileShardHeader.Digest(range);
        byte[] broken = first.clone();
        broken[broken.length - 1] ^= 1;
        changed.add(1, broken);
        changed.add(2, tail);
        assertTrue(!changed.verifies(decoded), "changed ciphertext accepted");
        assertThrows(GeneralSecurityException.class,
                () -> decoded.verifyFor(manifest, otherRelay.nodeId(), reservation, now));
        assertThrows(GeneralSecurityException.class, () -> decoded.verifyFor(manifest, relay.nodeId(), id(), now));
        assertThrows(GeneralSecurityException.class,
                () -> decoded.verifyFor(manifest, relay.nodeId(), reservation, expiry));
        assertThrows(GeneralSecurityException.class,
                () -> decoded.verifyFor(manifest, relay.nodeId(), reservation, now - TimeUnit.MINUTES.toMillis(6)));
        assertThrows(GeneralSecurityException.class, () -> FileShardHeader.create(relay, manifest, reservation,
                otherRelay.nodeId(), range, now, expiry, hash));
        assertThrows(IllegalArgumentException.class, () -> FileShardHeader.create(sender, manifest, reservation,
                relay.nodeId(), range, now, now + FileShardHeader.MAX_RETENTION + 1, hash));
        assertThrows(IOException.class, () -> FileShardHeader.decode(Arrays.copyOf(encoded, encoded.length + 1)));
        assertThrows(IOException.class, () -> FileShardHeader.decode(Arrays.copyOf(encoded, encoded.length - 1)));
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
        assertTrue(Arrays.equals(roundTrip.header().encode(), header.encode()), "Receipt changed the signed header");
        assertTrue(receipt.encode().length == 416, "receipt length");
        roundTrip.signature()[0] ^= 1;
        roundTrip.recipientKey()[0] ^= 1;
        roundTrip.verify();
        var replica = FileShardHeader.create(sender, manifest, id(), otherRelay.nodeId(), range, now, expiry,
                header.ciphertextHash());
        var wrongShard = new FileShardReceipt(replica, roundTrip.recipientKey(), roundTrip.signature());
        assertThrows(GeneralSecurityException.class, wrongShard::verify);
        assertThrows(GeneralSecurityException.class, () -> FileShardReceipt.create(sender, decoded));
        var forged = new FileShardReceipt(decoded, relay.keyPair().getPublic().getEncoded(), receipt.signature());
        assertThrows(GeneralSecurityException.class, forged::verify);
        byte[] badReceipt = receipt.encode();
        badReceipt[badReceipt.length - 1] ^= 1;
        assertThrows(GeneralSecurityException.class, () -> FileShardReceipt.decode(badReceipt).verify());
        assertThrows(IOException.class, () -> FileShardReceipt.decode(Arrays.copyOf(receipt.encode(), 415)));
        assertThrows(IOException.class, () -> FileShardReceipt.decode(Arrays.copyOf(receipt.encode(), 417)));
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
}
