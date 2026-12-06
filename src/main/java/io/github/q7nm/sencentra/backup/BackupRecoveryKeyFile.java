package io.github.q7nm.sencentra.backup;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;

public final class BackupRecoveryKeyFile {

    private BackupRecoveryKeyFile() {
    }

    public static void generate(Path path) throws IOException {
        path = path.toAbsolutePath().normalize();
        byte[] key = BackupArchive.generateRecoveryKey();
        boolean created = false;
        try {
            if (Files.getFileStore(path.getParent()).supportsFileAttributeView("posix"))
                Files.createFile(path,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            else
                Files.createFile(path);
            created = true;
            Files.write(path, key, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try (var channel = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            }
        } catch (IOException | RuntimeException e) {
            if (created) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            throw e;
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    public static byte[] read(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Recovery key must be a regular file");
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] key = input.readNBytes(33);
            if (key.length != 32) {
                Arrays.fill(key, (byte) 0);
                throw new IOException("Invalid recovery key file size");
            }
            return key;
        }
    }
}
