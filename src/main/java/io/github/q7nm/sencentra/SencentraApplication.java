package io.github.q7nm.sencentra;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.nio.file.Path;

import io.github.q7nm.sencentra.app.ProfileAccess;
import io.github.q7nm.sencentra.cli.ConsoleColors;
import io.github.q7nm.sencentra.cli.ConsoleLauncher;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.gui.startup.GtkApplication;

public final class SencentraApplication {

    private static final int DEFAULT_PORT = NetworkLimits.DEFAULT_PORT;

    private SencentraApplication() {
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

            try (ProfileAccess profile = ProfileAccess.open()) {
                if (options.gui()) {
                    GtkApplication.run(profile, options.networkDefaults(), options.port(), options.bindHost(),
                            options.advertisedHost());
                } else {
                    ConsoleLauncher.run(profile, options.networkDefaults(), options.port(), options.bindHost(),
                            options.advertisedHost());
                }
            }

        } catch (Exception | LinkageError exception) {
            System.err.println(ConsoleColors.red(tr("Sencentra could not start: ") + exception.getMessage()));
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
                    if (i + 1 >= args.length)
                        throw new IllegalArgumentException("Missing value for --bind");
                    bindHost = args[++i];
                    if (bindHost.isBlank())
                        throw new IllegalArgumentException("Bind address must not be empty");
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
                    if (restore != null || i + 1 >= args.length)
                        throw new IllegalArgumentException("Usage: --restore <archive>");
                    restore = Path.of(args[++i]);
                }
                case "--recovery-key" -> {
                    if (recoveryKey != null || i + 1 >= args.length)
                        throw new IllegalArgumentException("Usage: --recovery-key <file>");
                    recoveryKey = Path.of(args[++i]);
                }
                case "--replace" -> replace = true;
                case "--gui" -> gui = true;
                case "--help", "-h" -> {
                    return new Options(port, bindHost, advertisedHost, true, null, null, false, false, networkDefaults);
                }
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }

        if (restore == null && (replace || recoveryKey != null))
            throw new IllegalArgumentException("Restore options require --restore");
        if (restore != null && (networkOptions || gui))
            throw new IllegalArgumentException("Restore does not start the network or GUI");
        return new Options(port, bindHost, advertisedHost, false, restore, recoveryKey, replace, gui, networkDefaults);
    }

    private static void printUsage() {
        System.out.println(ConsoleColors.bold(ConsoleColors.cyan("Sencentra")));
        System.out.println();
        System.out.println(tr("Usage: %s [options]").formatted("sencentra"));
        System.out.println();
        System.out.println(tr("Options:"));
        printOption("--port <port>", tr("TCP port to listen on (default: %d)").formatted(DEFAULT_PORT));
        printOption("--bind <IP>", tr("Listen only on this local address (default: all interfaces)"));
        printOption("--host <host>", tr("Override advertised address (default: automatic)"));
        printOption("--network-defaults", tr("Ignore saved network preferences for this launch"));
        printOption("--restore <archive>", tr("Restore offline and exit"));
        printOption("--replace", tr("Explicitly allow replacement of an existing profile"));
        printOption("--recovery-key <file>", tr("Restore using a private recovery key file and a new password"));
        printOption("--gui", tr("Open the experimental GTK interface"));
        printOption("--help", tr("Show this help"));
    }

    private static void printOption(String option, String description) {
        System.out.printf("  %-23s %s%n", option, description);
    }

    private record Options(Integer port, String bindHost, String advertisedHost, boolean help, Path restore,
            Path recoveryKey, boolean replace, boolean gui, boolean networkDefaults) {
    }
}
