package io.github.q7nm.spark;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.cli.ConsoleApplication;
import io.github.q7nm.spark.identity.IdentityManager;
import io.github.q7nm.spark.identity.IdentityStorage;
import io.github.q7nm.spark.identity.NodeIdentity;
import io.github.q7nm.spark.security.VaultManager;
import io.github.q7nm.spark.config.AppPaths;
import io.github.q7nm.spark.cli.ConsoleColors;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.util.Arrays;

public final class SparkApplication {

    private static final int DEFAULT_PORT = 5000;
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
                        options.advertisedHost(),
                        vaultManager)) {

                    runtime.start();

                    System.out.println();
                    System.out.println(ConsoleColors.bold(ConsoleColors.cyan("SPARK P2P")));
                    System.out.println(ConsoleColors.green("SPARK is running."));
                    System.out.println("Node ID: " + ConsoleColors.cyan(identity.nodeId()));
                    System.out.println("Listening on port: "
                            + ConsoleColors.yellow(Integer.toString(runtime.getPort())));
                    System.out.println("Advertised address: " + runtime.getAdvertisedHost());
                    System.out.println("Type " + ConsoleColors.yellow("help")
                            + " to see available commands.");

                    new ConsoleApplication(runtime, input).run();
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

                if (identityStorage.isLegacyFormat()) {
                    NodeIdentity identity = identityStorage.loadLegacy(password);
                    identityStorage.save(identity);
                    System.out.println(ConsoleColors.green(
                            "Legacy identity format upgraded successfully."));
                    return identity;
                }

                return identityManager.loadIdentity();
            } finally {
                Arrays.fill(password, '\0');
            }
        }

        if (identityStorage.exists()) {
            System.out.println(ConsoleColors.yellow(
                    "Existing identity found. A one-time upgrade is required."));

            char[] password = readPassword(
                    input,
                    "Current identity password: ");

            try {
                NodeIdentity identity = identityStorage.loadLegacy(password);

                vaultManager.create(password);

                try {
                    identityStorage.save(identity);
                } catch (Exception exception) {
                    vaultManager.deleteVault();
                    throw exception;
                }

                System.out.println(ConsoleColors.green(
                        "Identity upgraded to the shared master-password vault."));

                return identity;

            } finally {
                Arrays.fill(password, '\0');
            }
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
        String advertisedHost = InetAddress.getLocalHost().getHostAddress();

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
                    return new Options(port, advertisedHost, true);
                }
                default -> throw new IllegalArgumentException(
                        "Unknown argument: " + args[i]);
            }
        }

        return new Options(port, advertisedHost, false);
    }

    private static void printUsage() {
        System.out.println(ConsoleColors.bold(ConsoleColors.cyan("SPARK P2P")));
        System.out.println();
        System.out.println("Usage: mvn exec:java -Dexec.args=\"[options]\"");
        System.out.println();
        System.out.println("Options:");
        System.out.println("  --port <port>   TCP port to listen on (default: 5000)");
        System.out.println("  --host <host>   Address announced to other peers");
        System.out.println("  --help          Show this help");
    }

    private record Options(
            int port,
            String advertisedHost,
            boolean help) {
    }
}
