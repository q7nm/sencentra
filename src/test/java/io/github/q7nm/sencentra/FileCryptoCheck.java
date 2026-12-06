package io.github.q7nm.sencentra;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.identity.NodeIdentity;

public final class FileCryptoCheck {

    private static void checkNodeIds() {
        check(NodeIdentity.isCanonicalId("0123456789abcdef".repeat(4)), "Canonical node ID");
        for (String invalid : new String[] { "", "a".repeat(63), "a".repeat(65), "A".repeat(64), "g".repeat(64),
                "０".repeat(64), "a".repeat(63) + "\n", " " + "a".repeat(63) }) {
            check(!NodeIdentity.isCanonicalId(invalid), "Non-canonical node ID accepted");
        }
    }

    public static void main(String[] args) throws Exception {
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
        check(manifest.equals(FileManifest.decode(manifest.encode())), "manifest round trip");
        check(manifest.chunkCount() == 3 && manifest.plaintextBytes(2) == 3, "chunk geometry");
        check(manifest.ciphertextBytes() == manifest.size() + 87, "encrypted byte accounting");
        check(manifest.ciphertextBytes(0) <= 256 * 1024, "relay chunk limit");
        var max = new FileManifest(UUID.randomUUID().toString(), source, destination, 1, "large.bin",
                "application/octet-stream", FileManifest.MAX_FILE_BYTES, sha256);
        check((long) (max.chunkCount() - 1) * FileManifest.CHUNK_BYTES + max.plaintextBytes(max.chunkCount() - 1) == max
                .size(), "1 GiB geometry");
        var empty = new FileManifest(UUID.randomUUID().toString(), source, destination, 1, "empty.txt", "text/plain", 0,
                HexFormat.of().formatHex(hash.digest()));
        check(empty.chunkCount() == 0 && empty.ciphertextBytes() == 0, "empty file geometry");
        reject(IllegalArgumentException.class, () -> empty.plaintextBytes(0));
        reject(IllegalArgumentException.class, () -> new FileManifest(manifest.transferId(), "A".repeat(64),
                destination, 1, "file.txt", "text/plain", 1, sha256));
        reject(IllegalArgumentException.class, () -> new FileManifest(manifest.transferId(), source, "b".repeat(63), 1,
                "file.txt", "text/plain", 1, sha256));
        reject(IllegalArgumentException.class, () -> new FileManifest(manifest.transferId(), source, destination, 1,
                "../escape", "image/png", 1, sha256));
        reject(IllegalArgumentException.class, () -> new FileManifest(manifest.transferId(), source, destination, 1,
                "CON.txt", "image/png", 1, sha256));
        reject(IllegalArgumentException.class, () -> new FileManifest(manifest.transferId(), source, destination, 1,
                "large.bin", "application/octet-stream", FileManifest.MAX_FILE_BYTES + 1, sha256));
        reject(IOException.class, () -> FileManifest.decode(Arrays.copyOf(manifest.encode(), 10)));
        reject(IOException.class,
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
            check(c0[0] == 1, "file chunk format is not v1");
            byte[] obsoleteChunk = c0.clone();
            obsoleteChunk[0] = 2;
            reject(GeneralSecurityException.class, () -> receiver.decrypt(0, obsoleteChunk));
            byte[] c1 = sender.encrypt(1, second);
            byte[] c2 = sender.encrypt(2, tail);
            check(Arrays.equals(tail, receiver.decrypt(2, c2)), "out-of-order tail");
            check(Arrays.equals(first, receiver.decrypt(0, c0)), "first chunk");
            check(Arrays.equals(second, receiver.decrypt(1, c1)), "second chunk");
            check(!Arrays.equals(c0, sender.encrypt(0, first)), "fresh nonce on retry");
            reject(GeneralSecurityException.class, () -> receiver.decrypt(1, c0));
            reject(GeneralSecurityException.class, () -> wrong.decrypt(0, c0));
            reject(GeneralSecurityException.class, () -> otherManifest.decrypt(0, c0));
            reject(IllegalArgumentException.class, () -> sender.encrypt(2, first));
            reject(IllegalArgumentException.class, () -> receiver.decrypt(2, c0));
            c0[c0.length - 1] ^= 1;
            reject(GeneralSecurityException.class, () -> receiver.decrypt(0, c0));
            sender.close();
            reject(IllegalStateException.class, () -> sender.encrypt(0, first));
        } finally {
            Arrays.fill(key, (byte) 0);
            Arrays.fill(wrongKey, (byte) 0);
        }
        System.out.println("Sencentra file manifest and chunk crypto checks passed");
    }

    private static void check(boolean condition, String reason) {
        if (!condition)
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
