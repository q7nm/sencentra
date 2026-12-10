package io.github.q7nm.sencentra.security.session;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class EncryptionService {

    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final String KEY_ALGORITHM = "AES";

    private static final int NONCE_SIZE = 12;
    private static final int TAG_SIZE = 128;
    private static final int VERSION = 1;
    private static final int HEADER_SIZE = 1 + NONCE_SIZE;
    private static final int TAG_BYTES = TAG_SIZE / 8;
    private static final int MAX_PLAINTEXT_SIZE = 512 * 1024;

    private static final byte[] AAD_DOMAIN = "SENCENTRA-MESSAGE-V1".getBytes(StandardCharsets.UTF_8);

    private final SecureRandom secureRandom;

    public EncryptionService() {
        this.secureRandom = new SecureRandom();
    }

    public byte[] encrypt(SessionKeys keys, String messageId, String sourceId, String destinationId, byte[] plaintext)
            throws GeneralSecurityException, IOException {

        if (keys == null)
            throw new IllegalArgumentException("Invalid encryption arguments");
        validateArguments(messageId, sourceId, destinationId);

        if (plaintext == null || plaintext.length == 0 || plaintext.length > MAX_PLAINTEXT_SIZE) {
            throw new IllegalArgumentException("Invalid plaintext size");
        }

        byte[] nonce = new byte[NONCE_SIZE];
        secureRandom.nextBytes(nonce);

        byte[] key = keys.sendKey();

        try {
            Cipher cipher = Cipher.getInstance(ALGORITHM);

            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, KEY_ALGORITHM),
                    new GCMParameterSpec(TAG_SIZE, nonce));

            cipher.updateAAD(createAad(messageId, sourceId, destinationId));

            byte[] ciphertext = cipher.doFinal(plaintext);

            ByteBuffer result = ByteBuffer.allocate(HEADER_SIZE + ciphertext.length);

            result.put((byte) VERSION);
            result.put(nonce);
            result.put(ciphertext);

            return result.array();

        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    public byte[] decrypt(SessionKeys keys, String messageId, String sourceId, String destinationId,
            byte[] encryptedPayload) throws GeneralSecurityException, IOException {
        if (keys == null)
            throw new IllegalArgumentException("Invalid encryption arguments");
        validateArguments(messageId, sourceId, destinationId);
        try (var receive = keys.receiveKeys()) {
            return decrypt(receive, messageId, sourceId, destinationId, encryptedPayload);
        }
    }

    public byte[] decrypt(ReceiveKeys keys, String messageId, String sourceId, String destinationId,
            byte[] encryptedPayload) throws GeneralSecurityException, IOException {
        if (keys == null)
            throw new IllegalArgumentException("Invalid encryption arguments");
        validateArguments(messageId, sourceId, destinationId);
        validateEnvelope(encryptedPayload);
        ByteBuffer buffer = ByteBuffer.wrap(encryptedPayload);
        buffer.get();

        byte[] nonce = new byte[NONCE_SIZE];
        buffer.get(nonce);
        byte[] ciphertext = new byte[buffer.remaining()];
        buffer.get(ciphertext);
        byte[] aad = createAad(messageId, sourceId, destinationId);
        var candidates = keys.copy();

        try {
            for (byte[] key : candidates) {
                Cipher cipher = Cipher.getInstance(ALGORITHM);
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, KEY_ALGORITHM),
                        new GCMParameterSpec(TAG_SIZE, nonce));
                cipher.updateAAD(aad);
                try {
                    return cipher.doFinal(ciphertext);
                } catch (AEADBadTagException _) {
                }
            }
            throw new AEADBadTagException("No matching receive key");
        } finally {
            candidates.forEach(key -> Arrays.fill(key, (byte) 0));
        }
    }

    public void validateEnvelope(byte[] encryptedPayload) throws GeneralSecurityException {
        if (encryptedPayload == null || encryptedPayload.length < HEADER_SIZE + TAG_BYTES
                || encryptedPayload.length > HEADER_SIZE + MAX_PLAINTEXT_SIZE + TAG_BYTES)
            throw new IllegalArgumentException("Invalid encrypted payload size");
        if (Byte.toUnsignedInt(encryptedPayload[0]) != VERSION)
            throw new GeneralSecurityException("Unsupported encrypted payload version");
    }

    private byte[] createAad(String messageId, String sourceId, String destinationId) throws IOException {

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

    private void validateArguments(String messageId, String sourceId, String destinationId) {
        if (messageId == null || messageId.isBlank() || sourceId == null || sourceId.isBlank() || destinationId == null
                || destinationId.isBlank()) {
            throw new IllegalArgumentException("Invalid encryption arguments");
        }

        if (messageId.length() > 256 || sourceId.length() > 256 || destinationId.length() > 256) {
            throw new IllegalArgumentException("Metadata is too long");
        }
    }
}
