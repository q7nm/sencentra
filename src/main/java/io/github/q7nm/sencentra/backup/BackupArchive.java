package io.github.q7nm.sencentra.backup;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import io.github.q7nm.sencentra.security.vault.VaultManager;

public final class BackupArchive {

    private static final int MAGIC = 0x534E424B;
    private static final int VERSION = 1;
    private static final int ID_BYTES = 16;
    private static final int VAULT_BYTES = 108;
    private static final int RECOVERY_BYTES = 60;
    private static final int CHUNK_BYTES = 1024 * 1024;
    private static final int TAG_BYTES = 16;
    public static final long MAX_PAYLOAD_BYTES = 64L * 1024 * 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    private BackupArchive() {
    }

    public static byte[] generateRecoveryKey() {
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        return key;
    }

    public static void write(Path payload, Path destination, VaultManager vault, byte[] recoveryKey)
            throws IOException, GeneralSecurityException {
        payload = payload.toAbsolutePath().normalize();
        destination = destination.toAbsolutePath().normalize();
        if (!Files.isRegularFile(payload, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Backup payload must be a regular file");
        long size = Files.size(payload);
        validateSize(size);
        byte[] id = new byte[ID_BYTES];
        RANDOM.nextBytes(id);
        Header header;
        byte[] key;
        synchronized (vault) {
            header = new Header(id, size, vault.snapshotForBackup(),
                    recoveryKey == null ? new byte[0] : vault.sealBackupRecovery(recoveryKey, id));
            key = archiveKey(vault, id);
        }
        Path temporary = null;
        Throwable failure = null;
        try {
            Path parent = destination.getParent();
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS))
                throw new FileAlreadyExistsException(destination.toString());
            temporary = privateTemp(parent);
            try (var input = new BufferedInputStream(Files.newInputStream(payload, LinkOption.NOFOLLOW_LINKS));
                    var output = new BufferedOutputStream(Files.newOutputStream(temporary))) {
                byte[] encoded = header.encode();
                output.write(encoded);
                transform(input, output, header, key, true);
            }
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            try {
                Files.createLink(destination, temporary);
            } catch (FileAlreadyExistsException exists) {
                throw exists;
            } catch (IOException | UnsupportedOperationException linkFailure) {
                throw new IOException("Could not publish backup without replacing an existing file. "
                        + "The destination must allow hard links.", linkFailure);
            }
        } catch (IOException | GeneralSecurityException | RuntimeException | Error error) {
            failure = error;
            throw error;
        } finally {
            Arrays.fill(key, (byte) 0);
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException cleanup) {
                    if (failure == null)
                        throw cleanup;
                    failure.addSuppressed(cleanup);
                }
            }
        }
    }

    public static void restore(Path archive, Path staging, char[] password)
            throws IOException, GeneralSecurityException {
        restoreInternal(archive, staging, password, null, null);
    }

    public static void restoreWithRecovery(Path archive, Path staging, byte[] recoveryKey, char[] newPassword)
            throws IOException, GeneralSecurityException {
        if (recoveryKey == null)
            throw new IllegalArgumentException("Missing recovery key");
        restoreInternal(archive, staging, null, recoveryKey, newPassword);
    }

    private static void restoreInternal(Path archive, Path staging, char[] password, byte[] recoveryKey,
            char[] newPassword) throws IOException, GeneralSecurityException {
        archive = archive.toAbsolutePath().normalize();
        staging = staging.toAbsolutePath().normalize();
        if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Backup archive must be a regular file");
        createPrivateDirectory(staging);
        Path vaultPath = staging.resolve("vault.bin");
        Path payloadPath = staging.resolve("payload.bin");
        boolean success = false;
        try {
            try (var input = new DataInputStream(
                    new BufferedInputStream(Files.newInputStream(archive, LinkOption.NOFOLLOW_LINKS)));
                    var vault = new VaultManager(vaultPath)) {
                Header header = Header.read(input);
                if (recoveryKey == null) {
                    createPrivateFile(vaultPath);
                    Files.write(vaultPath, header.vault());
                    vault.unlock(password);
                } else {
                    if (header.recovery().length == 0)
                        throw new GeneralSecurityException("Backup has no recovery envelope");
                    vault.restoreBackupRecovery(recoveryKey, header.id(), header.recovery(), newPassword);
                }
                byte[] key = archiveKey(vault, header.id());
                try {
                    createPrivateFile(payloadPath);
                    try (var output = new BufferedOutputStream(Files.newOutputStream(payloadPath))) {
                        transform(input, output, header, key, false);
                    }
                } finally {
                    Arrays.fill(key, (byte) 0);
                }
            }
            success = true;
        } finally {
            if (!success) {
                try {
                    Files.deleteIfExists(payloadPath);
                } finally {
                    try {
                        Files.deleteIfExists(vaultPath);
                    } finally {
                        Files.deleteIfExists(staging);
                    }
                }
            }
        }
    }

    private static byte[] archiveKey(VaultManager vault, byte[] id) throws GeneralSecurityException {
        byte[] root = vault.deriveKey("backup-archive-v1");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(root, "HmacSHA256"));
            return mac.doFinal(id);
        } finally {
            Arrays.fill(root, (byte) 0);
        }
    }

    private static void transform(InputStream input, OutputStream output, Header header, byte[] key, boolean encrypt)
            throws IOException, GeneralSecurityException {
        byte[] aad = MessageDigest.getInstance("SHA-256").digest(header.encode());
        long remaining = header.size();
        long index = 0;
        do {
            if (Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("Backup operation interrupted");
            int plainLength = (int) Math.min(CHUNK_BYTES, remaining);
            int length = plainLength + (encrypt ? 0 : TAG_BYTES);
            byte[] data = input.readNBytes(length);
            byte[] result = null;
            try {
                if (data.length != length)
                    throw new EOFException("Truncated backup payload");
                byte[] nonce = ByteBuffer.allocate(12).putInt(0).putLong(index).array();
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                        new GCMParameterSpec(128, nonce));
                cipher.updateAAD(aad);
                result = cipher.doFinal(data);
                output.write(result);
            } finally {
                Arrays.fill(data, (byte) 0);
                if (result != null)
                    Arrays.fill(result, (byte) 0);
            }
            remaining -= plainLength;
            index++;
        } while (remaining > 0);
        if (input.read() != -1)
            throw new IOException("Unexpected trailing backup data");
    }

    private static void validateSize(long size) throws IOException {
        if (size < 0 || size > MAX_PAYLOAD_BYTES)
            throw new IOException("Invalid backup payload size");
    }

    private static boolean posix(Path path) throws IOException {
        return Files.getFileStore(path).supportsFileAttributeView("posix");
    }

    private static Path privateTemp(Path parent) throws IOException {
        return posix(parent)
                ? Files.createTempFile(parent, ".sencentra-backup-", ".tmp",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(parent, ".sencentra-backup-", ".tmp");
    }

    private static void createPrivateFile(Path path) throws IOException {
        if (posix(path.getParent()))
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        else
            Files.createFile(path);
    }

    private static void createPrivateDirectory(Path path) throws IOException {
        if (posix(path.getParent()))
            Files.createDirectory(path,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        else
            Files.createDirectory(path);
    }

    private record Header(byte[] id, long size, byte[] vault, byte[] recovery) {

        byte[] encode() throws IOException {
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(bytes)) {
                out.writeInt(MAGIC);
                out.writeInt(VERSION);
                out.write(id);
                out.writeLong(size);
                out.write(vault);
                out.writeInt(recovery.length);
                out.write(recovery);
            }
            return bytes.toByteArray();
        }

        static Header read(DataInputStream in) throws IOException {
            if (in.readInt() != MAGIC || in.readInt() != VERSION)
                throw new IOException("Unsupported backup format");
            byte[] id = new byte[ID_BYTES];
            in.readFully(id);
            long size = in.readLong();
            validateSize(size);
            byte[] vault = new byte[VAULT_BYTES];
            in.readFully(vault);
            int recoveryLength = in.readInt();
            if (recoveryLength != 0 && recoveryLength != RECOVERY_BYTES)
                throw new IOException("Invalid backup recovery envelope size");
            byte[] recovery = new byte[recoveryLength];
            in.readFully(recovery);
            return new Header(id, size, vault, recovery);
        }
    }
}
