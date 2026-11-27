package io.github.q7nm.spark.identity;

import io.github.q7nm.spark.config.AppPaths;
import io.github.q7nm.spark.security.VaultManager;

import javax.crypto.Cipher;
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

public final class IdentityStorage {

    private static final int MAGIC = 0x53504152;
    private static final int VERSION = 2;
    private static final int LEGACY_VERSION = 1;

    private static final int LEGACY_ITERATIONS_MIN = 100_000;
    private static final int LEGACY_ITERATIONS_MAX = 2_000_000;
    private static final int LEGACY_KEY_LENGTH = 256;

    private static final int SALT_LENGTH = 16;
    private static final int IV_LENGTH = 12;
    private static final int GCM_TAG_LENGTH_BITS = 128;
    private static final int GCM_TAG_LENGTH_BYTES = 16;
    private static final int MAX_KEY_SIZE = 4096;

    private final Path identityFile;
    private final VaultManager vaultManager;
    private final SecureRandom random = new SecureRandom();

    public IdentityStorage(VaultManager vaultManager) {
        this(vaultManager, AppPaths.getKeysDirectory().resolve("identity.bin"));
    }

    public IdentityStorage(VaultManager vaultManager, Path identityFile) {
        if (vaultManager == null || identityFile == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }

        this.vaultManager = vaultManager;
        this.identityFile = identityFile.toAbsolutePath().normalize();
    }

    public boolean exists() {
        return Files.isRegularFile(identityFile);
    }

    public void save(NodeIdentity identity)
            throws IOException, GeneralSecurityException {

        if (identity == null || identity.keyPair() == null) {
            throw new IllegalArgumentException("Identity must not be null");
        }

        byte[] publicKey = identity.keyPair().getPublic().getEncoded();
        byte[] privateKey = identity.keyPair().getPrivate().getEncoded();
        byte[] encryptionKey = null;
        byte[] nonce = new byte[IV_LENGTH];
        byte[] encryptedPrivateKey = null;

        if (publicKey == null || privateKey == null) {
            throw new GeneralSecurityException("Keys cannot be encoded");
        }

        try {
            if (!calculateNodeId(publicKey).equals(identity.nodeId())) {
                throw new GeneralSecurityException(
                        "Node ID does not match public key");
            }

            verifyKeyPair(
                    identity.keyPair().getPublic(),
                    identity.keyPair().getPrivate());

            encryptionKey = vaultManager.deriveKey("identity");
            random.nextBytes(nonce);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(encryptionKey, "AES"),
                    new GCMParameterSpec(GCM_TAG_LENGTH_BITS, nonce));
            cipher.updateAAD(createAad(publicKey));
            encryptedPrivateKey = cipher.doFinal(privateKey);

            Path directory = identityFile.getParent();
            Files.createDirectories(directory);
            restrictDirectoryPermissions(directory);

            Path temporaryFile = createRestrictedTempFile(directory);

            try {
                try (DataOutputStream output = new DataOutputStream(
                        Files.newOutputStream(temporaryFile))) {

                    output.writeInt(MAGIC);
                    output.writeInt(VERSION);
                    writeBytes(output, publicKey);
                    writeBytes(output, nonce);
                    writeBytes(output, encryptedPrivateKey);
                }

                replaceFile(temporaryFile, identityFile);
                restrictFilePermissions(identityFile);

            } finally {
                Files.deleteIfExists(temporaryFile);
            }

        } finally {
            Arrays.fill(privateKey, (byte) 0);
            if (encryptionKey != null) {
                Arrays.fill(encryptionKey, (byte) 0);
            }
            if (encryptedPrivateKey != null) {
                Arrays.fill(encryptedPrivateKey, (byte) 0);
            }
        }
    }

    public NodeIdentity load()
            throws IOException, GeneralSecurityException {

        if (!vaultManager.isUnlocked()) {
            throw new IllegalStateException("Vault is locked");
        }

        byte[] publicKeyBytes;
        byte[] nonce;
        byte[] encryptedPrivateKey;

        try (DataInputStream input = new DataInputStream(
                Files.newInputStream(identityFile))) {

            if (input.readInt() != MAGIC) {
                throw new IOException("Invalid identity file");
            }

            if (input.readInt() != VERSION) {
                throw new IOException(
                        "Unsupported identity format. Migration may be required.");
            }

            publicKeyBytes = readBytes(input, 1, MAX_KEY_SIZE);
            nonce = readBytes(input, IV_LENGTH, IV_LENGTH);
            encryptedPrivateKey = readBytes(
                    input,
                    GCM_TAG_LENGTH_BYTES + 1,
                    MAX_KEY_SIZE);

            if (input.read() != -1) {
                throw new IOException("Unexpected data in identity file");
            }
        }

        byte[] encryptionKey = null;
        byte[] privateKeyBytes = null;

        try {
            encryptionKey = vaultManager.deriveKey("identity");

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    new SecretKeySpec(encryptionKey, "AES"),
                    new GCMParameterSpec(GCM_TAG_LENGTH_BITS, nonce));
            cipher.updateAAD(createAad(publicKeyBytes));

            privateKeyBytes = cipher.doFinal(encryptedPrivateKey);

            KeyFactory keyFactory = KeyFactory.getInstance("Ed25519");
            var publicKey = keyFactory.generatePublic(
                    new X509EncodedKeySpec(publicKeyBytes));
            var privateKey = keyFactory.generatePrivate(
                    new PKCS8EncodedKeySpec(privateKeyBytes));

            verifyKeyPair(publicKey, privateKey);

            return new NodeIdentity(
                    calculateNodeId(publicKeyBytes),
                    new java.security.KeyPair(publicKey, privateKey));

        } finally {
            Arrays.fill(encryptedPrivateKey, (byte) 0);
            if (encryptionKey != null) {
                Arrays.fill(encryptionKey, (byte) 0);
            }
            if (privateKeyBytes != null) {
                Arrays.fill(privateKeyBytes, (byte) 0);
            }
        }
    }

    public boolean isLegacyFormat() throws IOException {
        if (!exists()) {
            return false;
        }

        try (DataInputStream input = new DataInputStream(
                Files.newInputStream(identityFile))) {
            return input.readInt() == MAGIC
                    && input.readInt() == LEGACY_VERSION;
        }
    }

    public NodeIdentity loadLegacy(char[] password)
            throws IOException, GeneralSecurityException {

        if (password == null || password.length == 0) {
            throw new IllegalArgumentException("Password must not be empty");
        }

        int iterations;
        byte[] salt;
        byte[] iv;
        byte[] publicKeyBytes;
        byte[] encryptedPrivateKey;

        try (DataInputStream input = new DataInputStream(
                Files.newInputStream(identityFile))) {

            if (input.readInt() != MAGIC
                    || input.readInt() != LEGACY_VERSION) {
                throw new IOException("Identity is not in the legacy format");
            }

            iterations = input.readInt();

            if (iterations < LEGACY_ITERATIONS_MIN
                    || iterations > LEGACY_ITERATIONS_MAX) {
                throw new IOException("Invalid legacy password parameters");
            }

            salt = readBytes(input, SALT_LENGTH, SALT_LENGTH);
            iv = readBytes(input, IV_LENGTH, IV_LENGTH);
            publicKeyBytes = readBytes(input, 1, MAX_KEY_SIZE);
            encryptedPrivateKey = readBytes(
                    input,
                    GCM_TAG_LENGTH_BYTES + 1,
                    MAX_KEY_SIZE);

            if (input.read() != -1) {
                throw new IOException("Unexpected data in legacy identity file");
            }
        }

        byte[] encryptionKey = null;
        byte[] privateKeyBytes = null;

        try {
            PBEKeySpec passwordSpec = new PBEKeySpec(
                    password,
                    salt,
                    iterations,
                    LEGACY_KEY_LENGTH);

            try {
                encryptionKey = SecretKeyFactory.getInstance(
                        "PBKDF2WithHmacSHA256")
                        .generateSecret(passwordSpec)
                        .getEncoded();
            } finally {
                passwordSpec.clearPassword();
            }

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    new SecretKeySpec(encryptionKey, "AES"),
                    new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
            cipher.updateAAD(createLegacyAad(
                    iterations,
                    salt,
                    iv,
                    publicKeyBytes));

            privateKeyBytes = cipher.doFinal(encryptedPrivateKey);

            KeyFactory keyFactory = KeyFactory.getInstance("Ed25519");
            var publicKey = keyFactory.generatePublic(
                    new X509EncodedKeySpec(publicKeyBytes));
            var privateKey = keyFactory.generatePrivate(
                    new PKCS8EncodedKeySpec(privateKeyBytes));

            verifyKeyPair(publicKey, privateKey);

            return new NodeIdentity(
                    calculateNodeId(publicKeyBytes),
                    new java.security.KeyPair(publicKey, privateKey));

        } finally {
            Arrays.fill(encryptedPrivateKey, (byte) 0);
            if (encryptionKey != null) {
                Arrays.fill(encryptionKey, (byte) 0);
            }
            if (privateKeyBytes != null) {
                Arrays.fill(privateKeyBytes, (byte) 0);
            }
        }
    }

    private byte[] createAad(byte[] publicKey) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        try (DataOutputStream output = new DataOutputStream(buffer)) {
            output.writeInt(MAGIC);
            output.writeInt(VERSION);
            writeBytes(output, publicKey);
        }

        return buffer.toByteArray();
    }

    private byte[] createLegacyAad(
            int iterations,
            byte[] salt,
            byte[] iv,
            byte[] publicKey) throws IOException {

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        try (DataOutputStream output = new DataOutputStream(buffer)) {
            output.writeInt(MAGIC);
            output.writeInt(LEGACY_VERSION);
            output.writeInt(iterations);
            writeBytes(output, salt);
            writeBytes(output, iv);
            writeBytes(output, publicKey);
        }

        return buffer.toByteArray();
    }

    private String calculateNodeId(byte[] publicKey)
            throws GeneralSecurityException {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(publicKey));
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

    private void writeBytes(DataOutputStream output, byte[] data)
            throws IOException {
        output.writeInt(data.length);
        output.write(data);
    }

    private byte[] readBytes(
            DataInputStream input,
            int minLength,
            int maxLength) throws IOException {

        int length = input.readInt();

        if (length < minLength || length > maxLength) {
            throw new IOException("Invalid identity field length");
        }

        byte[] data = new byte[length];
        input.readFully(data);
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

        return Files.createTempFile(directory, "identity-", ".tmp");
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

    private boolean supportsPosix(Path path) throws IOException {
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
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(
                    source,
                    target,
                    StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
