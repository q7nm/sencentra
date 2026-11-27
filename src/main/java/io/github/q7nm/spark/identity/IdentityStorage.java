
package io.github.q7nm.spark.identity;

import io.github.q7nm.spark.config.AppPaths;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;

import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.HexFormat;

public class IdentityStorage {

    private static final int MAGIC = 0x53504152;
    private static final int VERSION = 1;

    private static final int ITERATIONS = 600_000;
    private static final int MIN_ITERATIONS = 100_000;
    private static final int MAX_ITERATIONS = 2_000_000;

    private static final int KEY_LENGTH = 256;

    private static final int SALT_LENGTH = 16;
    private static final int IV_LENGTH = 12;

    private static final int GCM_TAG_LENGTH_BITS = 128;
    private static final int GCM_TAG_LENGTH_BYTES = 16;

    private static final int MAX_KEY_SIZE = 4096;

    private static final Path IDENTITY_FILE = AppPaths.getKeysDirectory().resolve("identity.bin");

    private final SecureRandom random = new SecureRandom();

    public boolean exists() {
        return Files.exists(IDENTITY_FILE);
    }

    public void save(NodeIdentity identity, char[] password)
            throws IOException, GeneralSecurityException {

        if (identity == null || identity.keyPair() == null) {
            throw new IllegalArgumentException("Identity must not be null");
        }

        validatePassword(password);

        byte[] publicKey = identity.keyPair()
                .getPublic()
                .getEncoded();

        byte[] privateKey = identity.keyPair()
                .getPrivate()
                .getEncoded();

        if (publicKey == null || privateKey == null) {
            throw new GeneralSecurityException("Keys cannot be encoded");
        }

        byte[] encryptedPrivateKey = null;

        try {
            String calculatedNodeId = calculateNodeId(publicKey);

            if (!calculatedNodeId.equals(identity.nodeId())) {
                throw new GeneralSecurityException(
                        "Node ID does not match public key");
            }

            verifyKeyPair(
                    identity.keyPair().getPublic(),
                    identity.keyPair().getPrivate());

            byte[] salt = new byte[SALT_LENGTH];
            byte[] iv = new byte[IV_LENGTH];

            random.nextBytes(salt);
            random.nextBytes(iv);

            SecretKey secretKey = deriveKey(
                    password,
                    salt,
                    ITERATIONS);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");

            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    secretKey,
                    new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));

            cipher.updateAAD(
                    createAad(ITERATIONS, salt, iv, publicKey));

            encryptedPrivateKey = cipher.doFinal(privateKey);

            Path directory = IDENTITY_FILE.getParent();

            Files.createDirectories(directory);

            restrictDirectoryPermissions(directory);

            Path tempFile = createRestrictedTempFile(directory);

            try {
                try (DataOutputStream out = new DataOutputStream(
                        Files.newOutputStream(tempFile))) {

                    out.writeInt(MAGIC);
                    out.writeInt(VERSION);
                    out.writeInt(ITERATIONS);

                    writeBytes(out, salt);
                    writeBytes(out, iv);
                    writeBytes(out, publicKey);
                    writeBytes(out, encryptedPrivateKey);
                }

                replaceFile(tempFile, IDENTITY_FILE);

                restrictFilePermissions(IDENTITY_FILE);

            } finally {
                Files.deleteIfExists(tempFile);
            }

        } finally {
            Arrays.fill(privateKey, (byte) 0);

            if (encryptedPrivateKey != null) {
                Arrays.fill(encryptedPrivateKey, (byte) 0);
            }
        }
    }

    public NodeIdentity load(char[] password)
            throws IOException, GeneralSecurityException {

        validatePassword(password);

        int iterations;

        byte[] salt;
        byte[] iv;
        byte[] publicKeyBytes;
        byte[] encryptedPrivateKey;

        try (DataInputStream in = new DataInputStream(
                Files.newInputStream(IDENTITY_FILE))) {

            if (in.readInt() != MAGIC) {
                throw new IOException("Invalid identity file");
            }

            if (in.readInt() != VERSION) {
                throw new IOException("Unsupported identity version");
            }

            iterations = in.readInt();

            if (iterations < MIN_ITERATIONS
                    || iterations > MAX_ITERATIONS) {

                throw new IOException("Invalid PBKDF2 iteration count");
            }

            salt = readBytes(in, SALT_LENGTH, SALT_LENGTH);
            iv = readBytes(in, IV_LENGTH, IV_LENGTH);

            publicKeyBytes = readBytes(in, 1, MAX_KEY_SIZE);

            encryptedPrivateKey = readBytes(
                    in,
                    GCM_TAG_LENGTH_BYTES + 1,
                    MAX_KEY_SIZE);

            if (in.read() != -1) {
                throw new IOException("Unexpected data in identity file");
            }
        }

        byte[] privateKeyBytes = null;

        try {
            SecretKey secretKey = deriveKey(
                    password,
                    salt,
                    iterations);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");

            cipher.init(
                    Cipher.DECRYPT_MODE,
                    secretKey,
                    new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));

            cipher.updateAAD(
                    createAad(iterations, salt, iv, publicKeyBytes));

            privateKeyBytes = cipher.doFinal(encryptedPrivateKey);

            KeyFactory keyFactory = KeyFactory.getInstance("Ed25519");

            var publicKey = keyFactory.generatePublic(
                    new X509EncodedKeySpec(publicKeyBytes));

            var privateKey = keyFactory.generatePrivate(
                    new PKCS8EncodedKeySpec(privateKeyBytes));

            verifyKeyPair(publicKey, privateKey);

            String nodeId = calculateNodeId(publicKeyBytes);

            return new NodeIdentity(
                    nodeId,
                    new java.security.KeyPair(publicKey, privateKey));

        } finally {
            Arrays.fill(encryptedPrivateKey, (byte) 0);

            if (privateKeyBytes != null) {
                Arrays.fill(privateKeyBytes, (byte) 0);
            }
        }
    }

    private void verifyKeyPair(
            java.security.PublicKey publicKey,
            java.security.PrivateKey privateKey) throws GeneralSecurityException {

        byte[] challenge = new byte[32];
        byte[] signatureBytes = null;

        random.nextBytes(challenge);

        try {
            Signature signer = Signature.getInstance("Ed25519");

            signer.initSign(privateKey);
            signer.update(challenge);

            signatureBytes = signer.sign();

            Signature verifier = Signature.getInstance("Ed25519");

            verifier.initVerify(publicKey);
            verifier.update(challenge);

            if (!verifier.verify(signatureBytes)) {
                throw new GeneralSecurityException(
                        "Public and private keys do not match");
            }

        } finally {
            Arrays.fill(challenge, (byte) 0);

            if (signatureBytes != null) {
                Arrays.fill(signatureBytes, (byte) 0);
            }
        }
    }

    private String calculateNodeId(byte[] publicKey)
            throws GeneralSecurityException {

        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(publicKey);

        return HexFormat.of().formatHex(hash);
    }

    private SecretKey deriveKey(
            char[] password,
            byte[] salt,
            int iterations) throws GeneralSecurityException {

        PBEKeySpec spec = new PBEKeySpec(
                password,
                salt,
                iterations,
                KEY_LENGTH);

        try {
            SecretKeyFactory factory = SecretKeyFactory.getInstance(
                    "PBKDF2WithHmacSHA256");

            byte[] keyBytes = factory.generateSecret(spec).getEncoded();

            try {
                return new SecretKeySpec(keyBytes, "AES");

            } finally {
                Arrays.fill(keyBytes, (byte) 0);
            }

        } finally {
            spec.clearPassword();
        }
    }

    private byte[] createAad(
            int iterations,
            byte[] salt,
            byte[] iv,
            byte[] publicKey) throws IOException {

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        try (DataOutputStream out = new DataOutputStream(buffer)) {

            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeInt(iterations);

            writeBytes(out, salt);
            writeBytes(out, iv);
            writeBytes(out, publicKey);
        }

        return buffer.toByteArray();
    }

    private void validatePassword(char[] password) {

        if (password == null || password.length == 0) {
            throw new IllegalArgumentException(
                    "Password must not be empty");
        }
    }

    private void writeBytes(DataOutputStream out, byte[] data)
            throws IOException {

        out.writeInt(data.length);
        out.write(data);
    }

    private byte[] readBytes(
            DataInputStream in,
            int minSize,
            int maxSize) throws IOException {

        int length = in.readInt();

        if (length < minSize || length > maxSize) {
            throw new IOException("Invalid data length");
        }

        byte[] data = new byte[length];

        in.readFully(data);

        return data;
    }

    private Path createRestrictedTempFile(Path directory)
            throws IOException {

        if (supportsPosix(directory)) {

            return Files.createTempFile(
                    directory,
                    "identity-",
                    ".tmp",
                    PosixFilePermissions.asFileAttribute(
                            EnumSet.of(
                                    PosixFilePermission.OWNER_READ,
                                    PosixFilePermission.OWNER_WRITE)));
        }

        return Files.createTempFile(
                directory,
                "identity-",
                ".tmp");
    }

    private void restrictDirectoryPermissions(Path directory)
            throws IOException {

        if (supportsPosix(directory)) {

            Files.setPosixFilePermissions(
                    directory,
                    EnumSet.of(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE));
        }
    }

    private void restrictFilePermissions(Path file)
            throws IOException {

        if (supportsPosix(file)) {

            Files.setPosixFilePermissions(
                    file,
                    EnumSet.of(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE));
        }
    }

    private boolean supportsPosix(Path path)
            throws IOException {

        return Files.getFileStore(path)
                .supportsFileAttributeView("posix");
    }

    private void replaceFile(Path source, Path target)
            throws IOException {

        try {
            Files.move(
                    source,
                    target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);

        } catch (AtomicMoveNotSupportedException e) {

            Files.move(
                    source,
                    target,
                    StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
