package io.github.q7nm.sencentra.files.crypto;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;

public final class FileChunkCipher implements AutoCloseable {

    private static final byte VERSION = 1;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int KEY_BYTES = 32;
    private static final byte[] DOMAIN = "SENCENTRA-FILE-CHUNK-V1".getBytes(StandardCharsets.US_ASCII);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final FileManifest manifest;
    private final byte[] manifestDigest;
    private byte[] key;

    public FileChunkCipher(FileManifest manifest, byte[] key) throws GeneralSecurityException, IOException {
        this.manifest = Objects.requireNonNull(manifest);
        if (key == null || key.length != KEY_BYTES) {
            throw new IllegalArgumentException("File key must contain 32 bytes");
        }
        this.manifestDigest = manifest.digest();
        this.key = key.clone();
    }

    public static byte[] generateKey() {
        byte[] key = new byte[KEY_BYTES];
        RANDOM.nextBytes(key);
        return key;
    }

    public synchronized byte[] encrypt(int index, byte[] plaintext) throws GeneralSecurityException {
        ensureOpen();
        int expected = manifest.plaintextBytes(index);
        if (plaintext == null || plaintext.length != expected) {
            throw new IllegalArgumentException("Invalid file chunk plaintext size");
        }
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        Cipher cipher = initialize(Cipher.ENCRYPT_MODE, index, nonce);
        byte[] encrypted = cipher.doFinal(plaintext);
        return ByteBuffer.allocate(manifest.ciphertextBytes(index))
                .put(VERSION).put(nonce).put(encrypted).array();
    }

    public synchronized byte[] decrypt(int index, byte[] ciphertext) throws GeneralSecurityException {
        ensureOpen();
        if (ciphertext == null || ciphertext.length != manifest.ciphertextBytes(index)) {
            throw new IllegalArgumentException("Invalid file chunk ciphertext size");
        }
        ByteBuffer buffer = ByteBuffer.wrap(ciphertext);
        if (buffer.get() != VERSION)
            throw new GeneralSecurityException("Unknown file chunk format");
        byte[] nonce = new byte[NONCE_BYTES];
        buffer.get(nonce);
        Cipher cipher = initialize(Cipher.DECRYPT_MODE, index, nonce);
        return cipher.doFinal(ciphertext, 1 + NONCE_BYTES, ciphertext.length - 1 - NONCE_BYTES);
    }

    private Cipher initialize(int mode, int index, byte[] nonce) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(ByteBuffer.allocate(DOMAIN.length + 1 + manifestDigest.length + 2 * Integer.BYTES)
                .put(DOMAIN).put(VERSION).put(manifestDigest).putInt(index)
                .putInt(manifest.plaintextBytes(index)).array());
        return cipher;
    }

    private void ensureOpen() {
        if (key == null)
            throw new IllegalStateException("File cipher is closed");
    }

    @Override
    public synchronized void close() {
        if (key != null) {
            Arrays.fill(key, (byte) 0);
            key = null;
        }
    }
}
