package io.github.q7nm.sencentra.config;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

import org.jspecify.annotations.Nullable;

public final class AppPaths {

    private static final String APP_NAME = "sencentra";
    private static final Set<PosixFilePermission> PRIVATE_DIRECTORY = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> PRIVATE_FILE = PosixFilePermissions.fromString("rw-------");

    private static final boolean WINDOWS = System.getProperty("os.name").toLowerCase().contains("win");

    private static final boolean MACOS = System.getProperty("os.name").toLowerCase().contains("mac");

    private static final Path DATA_DIRECTORY = resolveDataDirectory();

    private AppPaths() {
    }

    private static Path resolveDataDirectory() {
        String home = System.getProperty("user.home");

        if (WINDOWS) {
            String localAppData = System.getenv("LOCALAPPDATA");

            if (localAppData != null && !localAppData.isBlank()) {
                return Path.of(localAppData, APP_NAME);
            }

            return Path.of(home, "AppData", "Local", APP_NAME);
        }

        if (MACOS) {
            return Path.of(home, "Library", "Application Support", APP_NAME);
        }

        return resolveXdgDataDirectory(home, System.getenv("XDG_DATA_HOME"));
    }

    static Path resolveXdgDataDirectory(String home, @Nullable String xdgDataHome) {
        if (xdgDataHome != null && !xdgDataHome.isBlank()) {
            try {
                Path base = Path.of(xdgDataHome);
                if (base.isAbsolute())
                    return base.resolve(APP_NAME);
            } catch (InvalidPathException _) {
            }
        }

        return Path.of(home, ".local", "share", APP_NAME);
    }

    public static Path getDataDirectory() {
        return DATA_DIRECTORY;
    }

    public static Path getDatabasePath() {
        return DATA_DIRECTORY.resolve("sencentra.db");
    }

    public static Path getKeysDirectory() {
        return DATA_DIRECTORY.resolve("keys");
    }

    public static void initialize() throws IOException {
        initialize(DATA_DIRECTORY);
    }

    public static void initialize(Path directory) throws IOException {
        Path profile = directory.toAbsolutePath().normalize();
        Path parent = profile.getParent();
        if (parent == null)
            throw new IOException("Invalid profile directory");
        Files.createDirectories(parent);
        createPrivateDirectory(profile);
        Path keys = profile.resolve("keys");
        createPrivateDirectory(keys);
        if (!Files.getFileStore(profile).supportsFileAttributeView("posix"))
            return;
        for (String name : new String[] { "sencentra.db", "sencentra.db-wal", "sencentra.db-shm" })
            secureFile(profile.resolve(name));
        secureFile(keys.resolve("vault.bin"));
        secureFile(keys.resolve("identity.bin"));
    }

    public static Path prepareDatabase(Path directory) throws IOException {
        Path database = directory.resolve("sencentra.db");
        if (Files.getFileStore(directory).supportsFileAttributeView("posix")) {
            try {
                Files.createFile(database, PosixFilePermissions.asFileAttribute(PRIVATE_FILE));
            } catch (FileAlreadyExistsException _) {
                secureFile(database);
            }
        }
        return database;
    }

    private static void createPrivateDirectory(Path directory) throws IOException {
        boolean posix = Files.getFileStore(directory.getParent()).supportsFileAttributeView("posix");
        try {
            if (posix)
                Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY));
            else
                Files.createDirectory(directory);
        } catch (FileAlreadyExistsException _) {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Profile path must be a real directory: " + directory);
        }
        if (posix)
            restrictPermissions(directory, PRIVATE_DIRECTORY);
    }

    private static void secureFile(Path path) throws IOException {
        try {
            if (!Boolean.TRUE.equals(Files.getAttribute(path, "basic:isRegularFile", LinkOption.NOFOLLOW_LINKS)))
                throw new IOException("Profile path must be a regular file: " + path);
            restrictPermissions(path, PRIVATE_FILE);
        } catch (NoSuchFileException _) {
        }
    }

    private static void restrictPermissions(Path path, Set<PosixFilePermission> permissions) throws IOException {
        if (!permissions.equals(Files.getAttribute(path, "posix:permissions", LinkOption.NOFOLLOW_LINKS)))
            Files.setAttribute(path, "posix:permissions", permissions, LinkOption.NOFOLLOW_LINKS);
    }
}
