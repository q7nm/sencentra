package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.identity.NodeIdentity;

@Tag("unit")
@Tag("file-crypto")
@Timeout(180)
final class FileCryptoTest {

    private static void checkNodeIds() {
        assertTrue(NodeIdentity.isCanonicalId("0123456789abcdef".repeat(4)), "Canonical node ID");
        for (String invalid : new String[] { "", "a".repeat(63), "a".repeat(65), "A".repeat(64), "g".repeat(64),
                "０".repeat(64), "a".repeat(63) + "\n", " " + "a".repeat(63) }) {
            assertTrue(!NodeIdentity.isCanonicalId(invalid), "Non-canonical node ID accepted");
        }
    }

    @Test
    void authenticatesManifestsAndChunks() throws Exception {
        checkNodeIds();
        String source = "a".repeat(64);
        String destination = "b".repeat(64);
        byte[] first = new byte[FileManifest.CHUNK_BYTES];
        byte[] second = new byte[FileManifest.CHUNK_BYTES];
        byte[] tail = { 1, 2, 3 };
        Arrays.fill(first, (byte) 5);
        Arrays.fill(second, (byte) 7);
        var hash = MessageDigest.getInstance("SHA-256");
        hash.update(first);
        hash.update(second);
        String sha256 = HexFormat.of().formatHex(hash.digest(tail));
        var manifest = new FileManifest(UUID.randomUUID().toString(), source, destination, 1, "пример.png", "image/png",
                first.length + second.length + tail.length, sha256);
        assertTrue(manifest.equals(FileManifest.decode(manifest.encode())), "manifest round trip");
        assertTrue(manifest.chunkCount() == 3 && manifest.plaintextBytes(2) == 3, "chunk geometry");
        assertTrue(manifest.ciphertextBytes() == manifest.size() + 87, "encrypted byte accounting");
        assertTrue(manifest.ciphertextBytes(0) <= 256 * 1024, "relay chunk limit");
        var max = new FileManifest(UUID.randomUUID().toString(), source, destination, 1, "large.bin",
                "application/octet-stream", FileManifest.MAX_FILE_BYTES, sha256);
        assertTrue((long) (max.chunkCount() - 1) * FileManifest.CHUNK_BYTES
                + max.plaintextBytes(max.chunkCount() - 1) == max.size(), "1 GiB geometry");
        var empty = new FileManifest(UUID.randomUUID().toString(), source, destination, 1, "empty.txt", "text/plain", 0,
                HexFormat.of().formatHex(hash.digest()));
        assertTrue(empty.chunkCount() == 0 && empty.ciphertextBytes() == 0, "empty file geometry");
        assertThrows(IllegalArgumentException.class, () -> empty.plaintextBytes(0));
        assertThrows(IllegalArgumentException.class, () -> new FileManifest(manifest.transferId(), "A".repeat(64),
                destination, 1, "file.txt", "text/plain", 1, sha256));
        assertThrows(IllegalArgumentException.class, () -> new FileManifest(manifest.transferId(), source,
                "b".repeat(63), 1, "file.txt", "text/plain", 1, sha256));
        assertThrows(IllegalArgumentException.class, () -> new FileManifest(manifest.transferId(), source, destination,
                1, "../escape", "image/png", 1, sha256));
        assertThrows(IllegalArgumentException.class, () -> new FileManifest(manifest.transferId(), source, destination,
                1, "CON.txt", "image/png", 1, sha256));
        assertThrows(IllegalArgumentException.class, () -> new FileManifest(manifest.transferId(), source, destination,
                1, "large.bin", "application/octet-stream", FileManifest.MAX_FILE_BYTES + 1, sha256));
        assertThrows(IOException.class, () -> FileManifest.decode(Arrays.copyOf(manifest.encode(), 10)));
        assertThrows(IOException.class,
                () -> FileManifest.decode(Arrays.copyOf(manifest.encode(), manifest.encode().length + 1)));

        byte[] key = FileChunkCipher.generateKey();
        byte[] wrongKey = FileChunkCipher.generateKey();
        try (var sender = new FileChunkCipher(manifest, key);
                var receiver = new FileChunkCipher(FileManifest.decode(manifest.encode()), key);
                var wrong = new FileChunkCipher(manifest, wrongKey);
                var otherManifest = new FileChunkCipher(
                        new FileManifest(manifest.transferId(), source, "c".repeat(64), manifest.createdAt(),
                                manifest.fileName(), manifest.mediaType(), manifest.size(), manifest.sha256()),
                        key)) {
            byte[] c0 = sender.encrypt(0, first);
            assertTrue(c0[0] == 1, "file chunk format is not v1");
            byte[] obsoleteChunk = c0.clone();
            obsoleteChunk[0] = 2;
            assertThrows(GeneralSecurityException.class, () -> receiver.decrypt(0, obsoleteChunk));
            byte[] c1 = sender.encrypt(1, second);
            byte[] c2 = sender.encrypt(2, tail);
            assertTrue(Arrays.equals(tail, receiver.decrypt(2, c2)), "out-of-order tail");
            assertTrue(Arrays.equals(first, receiver.decrypt(0, c0)), "first chunk");
            assertTrue(Arrays.equals(second, receiver.decrypt(1, c1)), "second chunk");
            assertTrue(!Arrays.equals(c0, sender.encrypt(0, first)), "fresh nonce on retry");
            assertThrows(GeneralSecurityException.class, () -> receiver.decrypt(1, c0));
            assertThrows(GeneralSecurityException.class, () -> wrong.decrypt(0, c0));
            assertThrows(GeneralSecurityException.class, () -> otherManifest.decrypt(0, c0));
            assertThrows(IllegalArgumentException.class, () -> sender.encrypt(2, first));
            assertThrows(IllegalArgumentException.class, () -> receiver.decrypt(2, c0));
            c0[c0.length - 1] ^= 1;
            assertThrows(GeneralSecurityException.class, () -> receiver.decrypt(0, c0));
            sender.close();
            assertThrows(IllegalStateException.class, () -> sender.encrypt(0, first));
        } finally {
            Arrays.fill(key, (byte) 0);
            Arrays.fill(wrongKey, (byte) 0);
        }
    }
}
