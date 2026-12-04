package io.github.q7nm.sencentra.security.vault;

import io.github.q7nm.sencentra.config.AppPaths;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.EnumSet;

public final class VaultManager implements AutoCloseable {

    private static final int MAGIC = 0x534E564C;
    private static final int VERSION = 1;

    private static final int KEY_SIZE = 32;
    private static final int SALT_SIZE = 16;
    private static final int NONCE_SIZE = 12;
    private static final int TAG_SIZE_BITS = 128;

    private static final int MEMORY_KIB = 65_536;
    private static final int ITERATIONS = 3;
    private static final int PARALLELISM = 1;

    private static final int MIN_MEMORY_KIB = 16_384;
    private static final int MAX_MEMORY_KIB = 262_144;
    private static final int MIN_ITERATIONS = 1;
    private static final int MAX_ITERATIONS = 10;
    private static final int MAX_PARALLELISM = 4;

    private final Path vaultFile;
    private final SecureRandom random = new SecureRandom();
    private byte[] masterKey;

    public VaultManager() {
        this(AppPaths.getKeysDirectory().resolve("vault.bin"));
    }

    public VaultManager(Path vaultFile) {
        if (vaultFile == null) {
            throw new IllegalArgumentException("Vault path must not be null");
        }
        this.vaultFile = vaultFile.toAbsolutePath().normalize();
    }

    public boolean exists() {
        return Files.isRegularFile(vaultFile);
    }

    public synchronized boolean isUnlocked() {
        return masterKey != null;
    }

    public synchronized void create(char[] password)
            throws IOException, GeneralSecurityException {

        validatePassword(password);

        if (exists()) {
            throw new IOException("Vault already exists");
        }

        byte[] salt = new byte[SALT_SIZE];
        byte[] nonce = new byte[NONCE_SIZE];
        byte[] newMasterKey = new byte[KEY_SIZE];
        byte[] passwordKey = null;
        byte[] encryptedMasterKey = null;

        random.nextBytes(salt);
        random.nextBytes(nonce);
        random.nextBytes(newMasterKey);

        try {
            passwordKey = derivePasswordKey(
                    password,
                    salt,
                    MEMORY_KIB,
                    ITERATIONS,
                    PARALLELISM);

            encryptedMasterKey = encrypt(
                    passwordKey,
                    nonce,
                    createAad(MEMORY_KIB, ITERATIONS, PARALLELISM, salt),
                    newMasterKey);

            writeVault(
                    MEMORY_KIB,
                    ITERATIONS,
                    PARALLELISM,
                    salt,
                    nonce,
                    encryptedMasterKey);

            lock();
            masterKey = newMasterKey.clone();

        } finally {
            Arrays.fill(newMasterKey, (byte) 0);
            if (passwordKey != null) {
                Arrays.fill(passwordKey, (byte) 0);
            }
            if (encryptedMasterKey != null) {
                Arrays.fill(encryptedMasterKey, (byte) 0);
            }
        }
    }

    public synchronized void unlock(char[] password)
            throws IOException, GeneralSecurityException {

        validatePassword(password);
        lock();
        masterKey = readMasterKey(password);
    }

    private byte[] readMasterKey(char[] password) throws IOException, GeneralSecurityException {
        int memory;
        int iterations;
        int parallelism;
        byte[] salt;
        byte[] nonce;
        byte[] encryptedMasterKey;

        try (DataInputStream input = new DataInputStream(
                Files.newInputStream(vaultFile))) {

            if (input.readInt() != MAGIC) {
                throw new IOException("Invalid vault file");
            }

            if (input.readInt() != VERSION) {
                throw new IOException("Unsupported vault version");
            }

            memory = input.readInt();
            iterations = input.readInt();
            parallelism = input.readInt();

            validateParameters(memory, iterations, parallelism);

            salt = readBytes(input, SALT_SIZE, SALT_SIZE);
            nonce = readBytes(input, NONCE_SIZE, NONCE_SIZE);
            encryptedMasterKey = readBytes(
                    input,
                    KEY_SIZE + TAG_SIZE_BITS / 8,
                    KEY_SIZE + TAG_SIZE_BITS / 8);

            if (input.read() != -1) {
                throw new IOException("Unexpected data in vault file");
            }
        }

        byte[] passwordKey = null;
        byte[] unlockedKey = null;

        try {
            passwordKey = derivePasswordKey(
                    password,
                    salt,
                    memory,
                    iterations,
                    parallelism);

            unlockedKey = decrypt(
                    passwordKey,
                    nonce,
                    createAad(memory, iterations, parallelism, salt),
                    encryptedMasterKey);

            if (unlockedKey.length != KEY_SIZE) {
                throw new GeneralSecurityException("Invalid vault master key");
            }

            return unlockedKey.clone();

        } catch (GeneralSecurityException exception) {
            throw new GeneralSecurityException(
                    "Incorrect password or damaged vault",
                    exception);
        } finally {
            Arrays.fill(encryptedMasterKey, (byte) 0);
            if (passwordKey != null) {
                Arrays.fill(passwordKey, (byte) 0);
            }
            if (unlockedKey != null) {
                Arrays.fill(unlockedKey, (byte) 0);
            }
        }
    }

    public synchronized byte[] deriveKey(String purpose)
            throws GeneralSecurityException {

        if (masterKey == null) {
            throw new IllegalStateException("Vault is locked");
        }

        if (purpose == null || !purpose.matches("[a-z0-9-]{1,64}")) {
            throw new IllegalArgumentException("Invalid key purpose");
        }

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(masterKey, "HmacSHA256"));
        mac.update(("SENCENTRA-VAULT-KEY-V1|" + purpose)
                .getBytes(StandardCharsets.UTF_8));
        mac.update((byte) 1);

        return mac.doFinal();
    }

    public synchronized void changePassword(
            char[] currentPassword,
            char[] newPassword) throws IOException, GeneralSecurityException {

        validatePassword(currentPassword);
        validatePassword(newPassword);
        if (masterKey == null)
            throw new IllegalStateException("Vault is locked");

        byte[] verified = readMasterKey(currentPassword);
        try {
            if (!MessageDigest.isEqual(masterKey, verified))
                throw new GeneralSecurityException("Vault does not match the unlocked master key");
            createReplacementVault(newPassword);
        } finally {
            Arrays.fill(verified, (byte) 0);
        }
    }

    private void createReplacementVault(char[] password)
            throws IOException, GeneralSecurityException {

        validatePassword(password);

        byte[] salt = new byte[SALT_SIZE];
        byte[] nonce = new byte[NONCE_SIZE];
        byte[] passwordKey = null;
        byte[] encryptedMasterKey = null;

        random.nextBytes(salt);
        random.nextBytes(nonce);

        try {
            passwordKey = derivePasswordKey(
                    password,
                    salt,
                    MEMORY_KIB,
                    ITERATIONS,
                    PARALLELISM);

            encryptedMasterKey = encrypt(
                    passwordKey,
                    nonce,
                    createAad(MEMORY_KIB, ITERATIONS, PARALLELISM, salt),
                    masterKey);

            writeVault(
                    MEMORY_KIB,
                    ITERATIONS,
                    PARALLELISM,
                    salt,
                    nonce,
                    encryptedMasterKey);

        } finally {
            if (passwordKey != null) {
                Arrays.fill(passwordKey, (byte) 0);
            }
            if (encryptedMasterKey != null) {
                Arrays.fill(encryptedMasterKey, (byte) 0);
            }
        }
    }

    public synchronized byte[] snapshotForBackup() throws IOException {
        if (masterKey == null)
            throw new IllegalStateException("Vault is locked");
        if (!Files.isRegularFile(vaultFile, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Missing backup vault");
        try (var input = Files.newInputStream(vaultFile, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(513);
            if (data.length != 108)
                throw new IOException("Invalid vault snapshot size");
            return data;
        }
    }

    public synchronized byte[] sealBackupRecovery(byte[] recoveryKey, byte[] archiveId)
            throws GeneralSecurityException {
        if (masterKey == null)
            throw new IllegalStateException("Vault is locked");
        validateRecoveryInputs(recoveryKey, archiveId);
        byte[] nonce = new byte[NONCE_SIZE];
        random.nextBytes(nonce);
        byte[] encrypted = encrypt(recoveryKey, nonce, recoveryAad(archiveId), masterKey);
        byte[] result = Arrays.copyOf(nonce, NONCE_SIZE + encrypted.length);
        System.arraycopy(encrypted, 0, result, NONCE_SIZE, encrypted.length);
        return result;
    }

    public synchronized void restoreBackupRecovery(byte[] recoveryKey, byte[] archiveId,
            byte[] sealed, char[] newPassword)
            throws IOException, GeneralSecurityException {
        validateRecoveryInputs(recoveryKey, archiveId);
        validatePassword(newPassword);
        if (masterKey != null || Files.exists(vaultFile, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Recovery requires a new vault");
        if (sealed == null || sealed.length != NONCE_SIZE + KEY_SIZE + TAG_SIZE_BITS / 8)
            throw new GeneralSecurityException("Invalid recovery envelope");
        byte[] recovered = decrypt(recoveryKey, Arrays.copyOf(sealed, NONCE_SIZE),
                recoveryAad(archiveId), Arrays.copyOfRange(sealed, NONCE_SIZE, sealed.length));
        try {
            if (recovered.length != KEY_SIZE)
                throw new GeneralSecurityException("Invalid recovered key");
            masterKey = recovered.clone();
            try {
                createReplacementVault(newPassword);
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                lock();
                throw e;
            }
        } finally {
            Arrays.fill(recovered, (byte) 0);
        }
    }

    private static void validateRecoveryInputs(byte[] recoveryKey, byte[] archiveId) {
        if (recoveryKey == null || recoveryKey.length != KEY_SIZE
                || archiveId == null || archiveId.length != 16)
            throw new IllegalArgumentException("Invalid backup recovery key or archive ID");
    }

    private static byte[] recoveryAad(byte[] archiveId) {
        byte[] domain = "SENCENTRA-BACKUP-RECOVERY-V1".getBytes(StandardCharsets.US_ASCII);
        byte[] aad = Arrays.copyOf(domain, domain.length + archiveId.length);
        System.arraycopy(archiveId, 0, aad, domain.length, archiveId.length);
        return aad;
    }

    public synchronized void deleteVault()
            throws IOException {

        lock();
        Files.deleteIfExists(vaultFile);
    }

    public synchronized void lock() {
        if (masterKey != null) {
            Arrays.fill(masterKey, (byte) 0);
            masterKey = null;
        }
    }

    @Override
    public void close() {
        lock();
    }

    private byte[] derivePasswordKey(
            char[] password,
            byte[] salt,
            int memory,
            int iterations,
            int parallelism) {

        Argon2Parameters parameters = new Argon2Parameters.Builder(
                Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(memory)
                .withIterations(iterations)
                .withParallelism(parallelism)
                .withSalt(salt)
                .build();

        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(parameters);

        byte[] key = new byte[KEY_SIZE];
        generator.generateBytes(password, key);

        return key;
    }

    private byte[] encrypt(
            byte[] key,
            byte[] nonce,
            byte[] aad,
            byte[] plaintext) throws GeneralSecurityException {

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                Cipher.ENCRYPT_MODE,
                new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(TAG_SIZE_BITS, nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(plaintext);
    }

    private byte[] decrypt(
            byte[] key,
            byte[] nonce,
            byte[] aad,
            byte[] ciphertext) throws GeneralSecurityException {

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                Cipher.DECRYPT_MODE,
                new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(TAG_SIZE_BITS, nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(ciphertext);
    }

    private byte[] createAad(
            int memory,
            int iterations,
            int parallelism,
            byte[] salt) throws IOException {

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        try (DataOutputStream output = new DataOutputStream(buffer)) {
            output.writeInt(MAGIC);
            output.writeInt(VERSION);
            output.writeInt(memory);
            output.writeInt(iterations);
            output.writeInt(parallelism);
            writeBytes(output, salt);
        }

        return buffer.toByteArray();
    }

    private void writeVault(
            int memory,
            int iterations,
            int parallelism,
            byte[] salt,
            byte[] nonce,
            byte[] encryptedMasterKey) throws IOException {

        Path directory = vaultFile.getParent();
        Files.createDirectories(directory);
        restrictDirectoryPermissions(directory);

        Path temporaryFile = createRestrictedTempFile(directory);

        try {
            try (DataOutputStream output = new DataOutputStream(
                    Files.newOutputStream(temporaryFile))) {

                output.writeInt(MAGIC);
                output.writeInt(VERSION);
                output.writeInt(memory);
                output.writeInt(iterations);
                output.writeInt(parallelism);
                writeBytes(output, salt);
                writeBytes(output, nonce);
                writeBytes(output, encryptedMasterKey);
            }

            try (FileChannel channel = FileChannel.open(temporaryFile, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            Files.move(temporaryFile, vaultFile, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);

        } finally {
            Files.deleteIfExists(temporaryFile);
        }
    }

    private void validateParameters(
            int memory,
            int iterations,
            int parallelism) throws IOException {

        if (memory < MIN_MEMORY_KIB || memory > MAX_MEMORY_KIB
                || iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS
                || parallelism < 1 || parallelism > MAX_PARALLELISM
                || memory < 8 * parallelism) {
            throw new IOException("Invalid Argon2id parameters");
        }
    }

    private void validatePassword(char[] password) {
        if (password == null || password.length < 8) {
            throw new IllegalArgumentException(
                    "Master password must contain at least 8 characters");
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
            throw new IOException("Invalid vault field length");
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
                    "vault-",
                    ".tmp",
                    PosixFilePermissions.asFileAttribute(
                            EnumSet.of(
                                    PosixFilePermission.OWNER_READ,
                                    PosixFilePermission.OWNER_WRITE)));
        }

        return Files.createTempFile(directory, "vault-", ".tmp");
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

    private boolean supportsPosix(Path path) throws IOException {
        return Files.getFileStore(path)
                .supportsFileAttributeView("posix");
    }

}
