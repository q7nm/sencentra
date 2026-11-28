package io.github.q7nm.spark;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.cli.ConsoleApplication;
import io.github.q7nm.spark.gui.GtkApplication;
import io.github.q7nm.spark.identity.IdentityManager;
import io.github.q7nm.spark.identity.IdentityStorage;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.security.vault.VaultManager;
import io.github.q7nm.spark.config.AppPaths;
import io.github.q7nm.spark.config.ProfileLock;
import io.github.q7nm.spark.config.NetworkLimits;
import io.github.q7nm.spark.config.NetworkPreferences;
import io.github.q7nm.spark.storage.DatabaseManager;
import io.github.q7nm.spark.storage.SettingsStorage;
import io.github.q7nm.spark.cli.ConsoleColors;
import io.github.q7nm.spark.cli.PasswordInput;

import io.github.q7nm.spark.backup.BackupRestore;
import io.github.q7nm.spark.backup.BackupRecoveryKeyFile;
import java.nio.file.Path;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Arrays;

public final class SparkApplication {

    private static final int DEFAULT_PORT = NetworkLimits.DEFAULT_PORT;

    private SparkApplication() {
    }

    public static void main(String[] args) {
        try {
            Options options = parseOptions(args);

            if (options.help()) {
                printUsage();
                return;
            }

            if (options.restore() != null) {
                restoreProfile(options);
                return;
            }

            try (var profileLock = ProfileLock.acquire(AppPaths.getDataDirectory())) {
                profileLock.recoverInterruptedReplacement();
                BufferedReader input = new BufferedReader(
                        new InputStreamReader(System.in));

                try (VaultManager vaultManager = new VaultManager()) {
                    IdentityStorage identityStorage = new IdentityStorage(vaultManager);
                    IdentityManager identityManager = new IdentityManager(identityStorage);

                    if (options.gui()) {
                        GtkApplication.run(vaultManager::exists, (password, confirmation) -> {
                            NodeRuntime runtime = null;
                            try {
                                AppPaths.initialize();
                                NodeIdentity identity = authenticateIdentity(identityManager, identityStorage,
                                        vaultManager, password, confirmation);
                                var network = networkPreferences(options);
                                runtime = new NodeRuntime(identity, network.port(), network.bindHost(),
                                        network.advertisedHost(), vaultManager);
                                runtime.start();
                                return new GtkApplication.Session(runtime, identity.nodeId(),
                                        runtime.getProfileName(), runtime.getPort());
                            } catch (Exception | LinkageError failure) {
                                try {
                                    if (runtime != null) runtime.close();
                                } finally {
                                    vaultManager.lock();
                                }
                                throw failure;
                            }
                        }, (archive, password, recovery, newPassword, replace) -> {
                            if (vaultManager.isUnlocked()) throw new IllegalStateException("Profile is unlocked");
                            byte[] key = null;
                            try {
                                if (recovery != null) key = BackupRecoveryKeyFile.read(recovery);
                                return BackupRestore.restoreLocked(archive, profileLock, password, key, newPassword, replace);
                            } finally {
                                if (key != null) Arrays.fill(key, (byte)0);
                            }
                        });
                        return;
                    }

                    AppPaths.initialize();
                    NodeIdentity identity = loadOrCreateIdentity(
                            identityManager,
                            identityStorage,
                            vaultManager,
                            input);

                    var network = networkPreferences(options);
                    try (NodeRuntime runtime = new NodeRuntime(
                            identity,
                            network.port(),
                            network.bindHost(),
                            network.advertisedHost(),
                            vaultManager)) {

                        try (ConsoleApplication console = new ConsoleApplication(runtime, input)) {
                            runtime.start();

                            System.out.println();
                            System.out.println(ConsoleColors.bold(ConsoleColors.cyan("SPARK P2P")));
                            System.out.println(ConsoleColors.green("SPARK is running."));
                            System.out.println("Node ID: " + ConsoleColors.cyan(identity.nodeId()));
                            if (runtime.getProfileName() != null) {
                                System.out.println("Profile name: " + ConsoleColors.bold(runtime.getProfileName()));
                            }
                            System.out.println("Listening on port: "
                                    + ConsoleColors.yellow(Integer.toString(runtime.getPort())));
                            System.out.println("Bind: " + runtime.getBindHost());
                            System.out.println("Advertised addresses: " + runtime.getAdvertisedHost());
                            System.out.println("Type " + ConsoleColors.yellow("help")
                                    + " to see available commands.");

                            console.run();
                        }
                    }
                }
            }

        } catch (Exception | LinkageError exception) {
            System.err.println(ConsoleColors.red(
                    "SPARK could not start: " + exception.getMessage()));
            exception.printStackTrace();
            System.exit(1);
        }
    }

    private static void restoreProfile(Options options) throws Exception {
        var input = new BufferedReader(new InputStreamReader(System.in));
        char[] password = null, confirmation = null;
        byte[] key = null;
        try {
            BackupRestore.Result result;
            if (options.recoveryKey() == null) {
                password = PasswordInput.read(input,"Backup master password: ");
                result = BackupRestore.restore(options.restore(),AppPaths.getDataDirectory(),password,options.replace());
            } else {
                key = BackupRecoveryKeyFile.read(options.recoveryKey());
                password = PasswordInput.read(input,"New master password: ");
                confirmation = PasswordInput.read(input,"Repeat new master password: ");
                if (!Arrays.equals(password,confirmation)) throw new IllegalArgumentException("Passwords do not match");
                result = BackupRestore.restoreWithRecovery(options.restore(),AppPaths.getDataDirectory(),key,password,options.replace());
            }
            System.out.println("Profile restored. Node ID: " + result.nodeId());
            if (result.previousProfile()!=null) System.out.println("Previous profile retained: " + result.previousProfile());
            System.out.println("Start SPARK normally to use the restored profile.");
        } finally {
            if (password!=null) Arrays.fill(password,'\0');
            if (confirmation!=null) Arrays.fill(confirmation,'\0');
            if (key!=null) Arrays.fill(key,(byte)0);
        }
    }

    private static void validateIdentityFiles(IdentityStorage identityStorage, VaultManager vaultManager)
            throws IOException {
        if (vaultManager.exists() != identityStorage.exists()) {
            throw new IOException("Vault and identity files do not match. Preserve the profile and restore a valid backup.");
        }
    }

    private static NodeIdentity authenticateIdentity(IdentityManager identityManager,
            IdentityStorage identityStorage, VaultManager vaultManager, char[] password,
            char[] confirmation) throws Exception {
        validateIdentityFiles(identityStorage, vaultManager);
        if (vaultManager.exists()) {
            vaultManager.unlock(password);
            return identityManager.loadIdentity();
        }
        if (!Arrays.equals(password, confirmation)) {
            throw new IllegalArgumentException("Passwords do not match");
        }
        vaultManager.create(password);
        try {
            return identityManager.createIdentity();
        } catch (Exception exception) {
            vaultManager.deleteVault();
            throw exception;
        }
    }

    private static NodeIdentity loadOrCreateIdentity(IdentityManager identityManager,
            IdentityStorage identityStorage, VaultManager vaultManager, BufferedReader input) throws Exception {
        validateIdentityFiles(identityStorage, vaultManager);
        boolean create = !vaultManager.exists();
        if (create) {
            System.out.println(ConsoleColors.yellow("No identity found. Creating a new SPARK vault."));
        }
        char[] password = null;
        char[] confirmation = null;
        try {
            password = PasswordInput.read(input, create ? "Create master password: " : "Master password: ");
            if (create) confirmation = PasswordInput.read(input, "Repeat master password: ");
            return authenticateIdentity(identityManager, identityStorage, vaultManager, password, confirmation);
        } finally {
            if (password != null) Arrays.fill(password, '\0');
            if (confirmation != null) Arrays.fill(confirmation, '\0');
        }
    }

    private static NetworkPreferences networkPreferences(Options options) throws Exception {
        NetworkPreferences saved;
        if (options.networkDefaults()) saved = NetworkPreferences.defaults();
        else {
            var database = new DatabaseManager();
            database.initialize();
            saved = NetworkPreferences.load(new SettingsStorage(database));
        }
        return saved.override(options.port(), options.bindHost(), options.advertisedHost());
    }

    private static Options parseOptions(String[] args) throws Exception {
        Integer port = null;
        String bindHost = null;
        String advertisedHost = null;
        Path restore = null, recoveryKey = null;
        boolean replace = false, networkOptions = false, gui = false, networkDefaults = false;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> {
                    networkOptions = true;
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("Missing value for --port");
                    }

                    port = Integer.parseInt(args[++i]);

                    if (port < 1 || port > 65535) {
                        throw new IllegalArgumentException("Port must be between 1 and 65535");
                    }
                }
                case "--bind" -> {
                    networkOptions = true;
                    if (i + 1 >= args.length) throw new IllegalArgumentException("Missing value for --bind");
                    bindHost = args[++i];
                    if (bindHost.isBlank()) throw new IllegalArgumentException("Bind address must not be empty");
                }
                case "--host" -> {
                    networkOptions = true;
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("Missing value for --host");
                    }

                    advertisedHost = args[++i];

                    if (advertisedHost.isBlank()) {
                        throw new IllegalArgumentException("Host must not be empty");
                    }
                }
                case "--network-defaults" -> {
                    networkOptions = true;
                    networkDefaults = true;
                }
                case "--restore" -> {
                    if (restore!=null || i+1>=args.length) throw new IllegalArgumentException("Usage: --restore <archive>");
                    restore=Path.of(args[++i]);
                }
                case "--recovery-key" -> {
                    if (recoveryKey!=null || i+1>=args.length) throw new IllegalArgumentException("Usage: --recovery-key <file>");
                    recoveryKey=Path.of(args[++i]);
                }
                case "--replace" -> replace=true;
                case "--gui" -> gui=true;
                case "--help", "-h" -> {
                    return new Options(port, bindHost, advertisedHost, true, null, null, false, false, networkDefaults);
                }
                default -> throw new IllegalArgumentException(
                        "Unknown argument: " + args[i]);
            }
        }

        if (restore==null && (replace || recoveryKey!=null)) throw new IllegalArgumentException("Restore options require --restore");
        if (restore!=null && (networkOptions || gui)) throw new IllegalArgumentException("Restore does not start the network or GUI");
        return new Options(port, bindHost, advertisedHost, false, restore, recoveryKey, replace, gui, networkDefaults);
    }

    private static void printUsage() {
        System.out.println(ConsoleColors.bold(ConsoleColors.cyan("SPARK P2P")));
        System.out.println();
        System.out.println("Usage: mvn exec:java -Dexec.args=\"[options]\"");
        System.out.println();
        System.out.println("Options:");
        System.out.println("  --port <port>   TCP port to listen on (default: " + DEFAULT_PORT + ")");
        System.out.println("  --bind <IP>     Listen only on this local address (default: all interfaces)");
        System.out.println("  --host <host>   Override advertised address (default: automatic)");
        System.out.println("  --network-defaults     Ignore saved network preferences for this launch");
        System.out.println("  --restore <archive>     Restore offline and exit");
        System.out.println("  --replace               Explicitly allow replacement of an existing profile");
        System.out.println("  --recovery-key <file>   Restore using a private recovery key file and a new password");
        System.out.println("  --gui           Open the experimental GTK interface");
        System.out.println("  --help          Show this help");
    }

    private record Options(
            Integer port,
            String bindHost,
            String advertisedHost,
            boolean help, Path restore, Path recoveryKey, boolean replace, boolean gui, boolean networkDefaults) {
    }
}
