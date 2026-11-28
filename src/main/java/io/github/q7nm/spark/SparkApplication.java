package io.github.q7nm.spark;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.cli.ConsoleApplication;
import io.github.q7nm.spark.identity.IdentityManager;
import io.github.q7nm.spark.identity.IdentityStorage;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.security.vault.VaultManager;
import io.github.q7nm.spark.config.AppPaths;
import io.github.q7nm.spark.config.NetworkLimits;
import io.github.q7nm.spark.cli.ConsoleColors;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Arrays;

public final class SparkApplication {

    private static final int DEFAULT_PORT = NetworkLimits.DEFAULT_PORT;
    private static boolean passwordWarningShown;

    private SparkApplication() {
    }

    public static void main(String[] args) {
        try {
            Options options = parseOptions(args);

            if (options.help()) {
                printUsage();
                return;
            }

            AppPaths.initialize();

            BufferedReader input = new BufferedReader(
                    new InputStreamReader(System.in));

            try (VaultManager vaultManager = new VaultManager()) {
                IdentityStorage identityStorage = new IdentityStorage(vaultManager);
                IdentityManager identityManager = new IdentityManager(identityStorage);

                NodeIdentity identity = loadOrCreateIdentity(
                        identityManager,
                        identityStorage,
                        vaultManager,
                        input);

                try (NodeRuntime runtime = new NodeRuntime(
                        identity,
                        options.port(),
                        options.bindHost(),
                        options.advertisedHost(),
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

        } catch (Exception exception) {
            System.err.println(ConsoleColors.red(
                    "SPARK could not start: " + exception.getMessage()));
            exception.printStackTrace();
            System.exit(1);
        }
    }

    private static NodeIdentity loadOrCreateIdentity(
            IdentityManager identityManager,
            IdentityStorage identityStorage,
            VaultManager vaultManager,
            BufferedReader input) throws Exception {

        if (vaultManager.exists()) {
            if (!identityStorage.exists()) {
                throw new IOException(
                        "Vault exists, but the identity file is missing");
            }

            char[] password = readPassword(input, "Master password: ");

            try {
                vaultManager.unlock(password);

                return identityManager.loadIdentity();
            } finally {
                Arrays.fill(password, '\0');
            }
        }

        if (identityStorage.exists()) {
            throw new IOException(
                    "An identity file exists without a vault. "
                            + "The current build requires a vault. "
                            + "Delete the SPARK data directory and restart.");
        }

        System.out.println(ConsoleColors.yellow(
                "No identity found. Creating a new SPARK vault."));

        char[] password = readPassword(input, "Create master password: ");
        char[] confirmation = readPassword(input, "Repeat master password: ");

        try {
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

        } finally {
            Arrays.fill(password, '\0');
            Arrays.fill(confirmation, '\0');
        }
    }

    private static char[] readPassword(
            BufferedReader input,
            String prompt) throws IOException {

        java.io.Console console = System.console();

        if (console != null) {
            char[] password = console.readPassword("%s", prompt);

            if (password == null) {
                throw new IOException("Input was closed");
            }

            return password;
        }

        if (!passwordWarningShown) {
            System.out.println(ConsoleColors.yellow(
                    "Warning: password input cannot be hidden in this terminal."));
            passwordWarningShown = true;
        }

        System.out.print(prompt);
        String password = input.readLine();

        if (password == null) {
            throw new IOException("Input was closed");
        }

        return password.toCharArray();
    }

    private static Options parseOptions(String[] args) throws Exception {
        int port = DEFAULT_PORT;
        String bindHost = null;
        String advertisedHost = null;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("Missing value for --port");
                    }

                    port = Integer.parseInt(args[++i]);

                    if (port < 1 || port > 65535) {
                        throw new IllegalArgumentException("Port must be between 1 and 65535");
                    }
                }
                case "--bind" -> {
                    if (i + 1 >= args.length) throw new IllegalArgumentException("Missing value for --bind");
                    bindHost = args[++i];
                    if (bindHost.isBlank()) throw new IllegalArgumentException("Bind address must not be empty");
                }
                case "--host" -> {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("Missing value for --host");
                    }

                    advertisedHost = args[++i];

                    if (advertisedHost.isBlank()) {
                        throw new IllegalArgumentException("Host must not be empty");
                    }
                }
                case "--help", "-h" -> {
                    return new Options(port, bindHost, advertisedHost, true);
                }
                default -> throw new IllegalArgumentException(
                        "Unknown argument: " + args[i]);
            }
        }

        return new Options(port, bindHost, advertisedHost, false);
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
        System.out.println("  --help          Show this help");
    }

    private record Options(
            int port,
            String bindHost,
            String advertisedHost,
            boolean help) {
    }
}
