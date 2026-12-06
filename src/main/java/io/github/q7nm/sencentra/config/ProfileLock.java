package io.github.q7nm.sencentra.config;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

public final class ProfileLock implements AutoCloseable {

    private final Path profile;
    private final FileChannel channel;
    private final FileLock lock;

    private ProfileLock(Path profile, FileChannel channel, FileLock lock) {
        this.profile = profile;
        this.channel = channel;
        this.lock = lock;
    }

    public static ProfileLock acquire(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        if (absolute.getParent() == null)
            throw new IOException("Invalid profile directory");
        Files.createDirectories(absolute.getParent());
        Path profile = absolute.getParent().toRealPath().resolve(absolute.getFileName());
        if (Files.exists(profile, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(profile, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Profile must be a real directory");
        Path lockPath = profile.resolveSibling("." + profile.getFileName() + ".lock");
        var options = Set.<OpenOption>of(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        FileChannel channel = Files.getFileStore(profile.getParent()).supportsFileAttributeView("posix")
                ? FileChannel.open(lockPath, options,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : FileChannel.open(lockPath, options);
        try {
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException e) {
                throw new IOException("Sencentra profile is already in use", e);
            }
            if (lock == null)
                throw new IOException("Sencentra profile is already in use");
            return new ProfileLock(profile, channel, lock);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    public Path profile() {
        return profile;
    }

    public Path previousProfile() {
        return profile.resolveSibling("." + profile.getFileName() + ".restore-previous");
    }

    public void recoverInterruptedReplacement() throws IOException {
        if (!lock.isValid())
            throw new IOException("Profile lock is not held");
        Path previous = previousProfile();
        if (!Files.exists(profile, LinkOption.NOFOLLOW_LINKS) && Files.exists(previous, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(previous, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Invalid retained profile");
            Files.move(previous, profile, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    @Override
    public void close() throws IOException {
        try {
            lock.release();
        } finally {
            channel.close();
        }
    }
}
