package io.github.q7nm.sencentra.security.vault;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

public final class HistoryEncryptionService implements AutoCloseable {

    private static final int VERSION = 1;
    private static final int NONCE_SIZE = 12;
    private static final int TAG_SIZE_BITS = 128;
    private static final int TAG_SIZE_BYTES = TAG_SIZE_BITS / 8;
    private static final int HEADER_SIZE = 1 + NONCE_SIZE;
    private static final int MAX_TEXT_SIZE = 512 * 1024;
    private static final byte[] AAD_DOMAIN =
            "SENCENTRA-LOCAL-HISTORY-V1".getBytes(StandardCharsets.UTF_8);

    private final SecureRandom random = new SecureRandom();
    private byte[] historyKey;

    public HistoryEncryptionService(byte[] historyKey) {
        if (historyKey == null || historyKey.length != 32) {
            throw new IllegalArgumentException("History key must be 256 bits");
        }
        this.historyKey = historyKey.clone();
    }

    public synchronized byte[] encrypt(
            byte[] plaintext,
            String messageId,
            String sourceId,
            String destinationId) throws GeneralSecurityException, IOException {

        validateMetadata(messageId, sourceId, destinationId);
        ensureUnlocked();

        if (plaintext == null || plaintext.length == 0
                || plaintext.length > MAX_TEXT_SIZE) {
            throw new IllegalArgumentException("Invalid history message size");
        }

        byte[] nonce = new byte[NONCE_SIZE];
        random.nextBytes(nonce);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                Cipher.ENCRYPT_MODE,
                new SecretKeySpec(historyKey, "AES"),
                new GCMParameterSpec(TAG_SIZE_BITS, nonce));
        cipher.updateAAD(createAad(messageId, sourceId, destinationId));

        byte[] ciphertext = cipher.doFinal(plaintext);
        ByteBuffer result = ByteBuffer.allocate(HEADER_SIZE + ciphertext.length);
        result.put((byte) VERSION);
        result.put(nonce);
        result.put(ciphertext);
        Arrays.fill(ciphertext, (byte) 0);
        return result.array();
    }

    public synchronized byte[] decrypt(
            byte[] encryptedPayload,
            String messageId,
            String sourceId,
            String destinationId) throws GeneralSecurityException, IOException {

        validateMetadata(messageId, sourceId, destinationId);
        ensureUnlocked();

        if (encryptedPayload == null
                || encryptedPayload.length < HEADER_SIZE + TAG_SIZE_BYTES
                || encryptedPayload.length > HEADER_SIZE + MAX_TEXT_SIZE + TAG_SIZE_BYTES) {
            throw new IllegalArgumentException("Invalid encrypted history payload");
        }

        ByteBuffer buffer = ByteBuffer.wrap(encryptedPayload);
        if (Byte.toUnsignedInt(buffer.get()) != VERSION) {
            throw new GeneralSecurityException("Unsupported local history format");
        }

        byte[] nonce = new byte[NONCE_SIZE];
        buffer.get(nonce);
        byte[] ciphertext = new byte[buffer.remaining()];
        buffer.get(ciphertext);

        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    new SecretKeySpec(historyKey, "AES"),
                    new GCMParameterSpec(TAG_SIZE_BITS, nonce));
            cipher.updateAAD(createAad(messageId, sourceId, destinationId));
            return cipher.doFinal(ciphertext);
        } finally {
            Arrays.fill(ciphertext, (byte) 0);
        }
    }

    @Override
    public synchronized void close() {
        if (historyKey != null) {
            Arrays.fill(historyKey, (byte) 0);
            historyKey = null;
        }
    }

    private void ensureUnlocked() {
        if (historyKey == null) {
            throw new IllegalStateException("Local history is locked");
        }
    }

    private void validateMetadata(String messageId, String sourceId, String destinationId) {
        if (messageId == null || messageId.isBlank()
                || sourceId == null || sourceId.isBlank()
                || destinationId == null || destinationId.isBlank()
                || messageId.length() > 256
                || sourceId.length() > 256
                || destinationId.length() > 256) {
            throw new IllegalArgumentException("Invalid history metadata");
        }
    }

    private byte[] createAad(
            String messageId,
            String sourceId,
            String destinationId) throws IOException {

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(buffer)) {
            writeBytes(output, AAD_DOMAIN);
            writeBytes(output, messageId.getBytes(StandardCharsets.UTF_8));
            writeBytes(output, sourceId.getBytes(StandardCharsets.UTF_8));
            writeBytes(output, destinationId.getBytes(StandardCharsets.UTF_8));
        }
        return buffer.toByteArray();
    }

    private void writeBytes(DataOutputStream output, byte[] data) throws IOException {
        output.writeInt(data.length);
        output.write(data);
    }
}
