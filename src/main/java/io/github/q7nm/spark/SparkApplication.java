package io.github.q7nm.spark;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.app.ProfileAccess;
import io.github.q7nm.spark.cli.ConsoleLauncher;
import io.github.q7nm.spark.gui.GtkApplication;
import io.github.q7nm.spark.config.AppPaths;
import io.github.q7nm.spark.config.ProfileLock;
import io.github.q7nm.spark.config.NetworkLimits;
import io.github.q7nm.spark.cli.ConsoleColors;

import java.nio.file.Path;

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
                ConsoleLauncher.restore(options.restore(), options.recoveryKey(), options.replace());
                return;
            }

            try (var profileLock = ProfileLock.acquire(AppPaths.getDataDirectory())) {
                profileLock.recoverInterruptedReplacement();

                try (ProfileAccess profile = new ProfileAccess(profileLock)) {
                    if (options.gui()) {
                        GtkApplication.run(profile::exists, (password, confirmation) -> {
                            NodeRuntime runtime = null;
                            try {
                                AppPaths.initialize();
                                runtime = profile.createRuntime(password, confirmation,
                                        options.networkDefaults(), options.port(), options.bindHost(), options.advertisedHost());
                                runtime.start();
                                return new GtkApplication.Session(runtime, runtime.getNodeId(),
                                        runtime.getProfileName(), runtime.getPort());
                            } catch (Exception | LinkageError failure) {
                                try {
                                    if (runtime != null) runtime.close();
                                } finally {
                                    profile.lock();
                                }
                                throw failure;
                            }
                        }, profile::restore);
                        return;
                    }

                    ConsoleLauncher.run(profile, options.networkDefaults(),
                            options.port(), options.bindHost(), options.advertisedHost());
                }
            }

        } catch (Exception | LinkageError exception) {
            System.err.println(ConsoleColors.red(
                    "SPARK could not start: " + exception.getMessage()));
            exception.printStackTrace();
            System.exit(1);
        }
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
