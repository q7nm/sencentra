package io.github.q7nm.sencentra.cli;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.ProfileAccess;
import io.github.q7nm.sencentra.backup.BackupRecoveryKeyFile;
import io.github.q7nm.sencentra.backup.BackupRestore;
import io.github.q7nm.sencentra.config.AppPaths;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.Arrays;

public final class ConsoleLauncher {
    private ConsoleLauncher() {
    }

    public static void run(ProfileAccess profile, boolean networkDefaults,
            Integer port, String bindHost, String advertisedHost) throws Exception {
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in));
        NodeRuntime runtime = openRuntime(profile, input, networkDefaults, port, bindHost, advertisedHost);
        try (ConsoleApplication console = new ConsoleApplication(runtime, input)) {
            profile.startRuntime();

            System.out.println();
            System.out.println(ConsoleColors.bold(ConsoleColors.cyan("Sencentra")));
            System.out.println(ConsoleColors.green("Sencentra is running."));
            System.out.println("Node ID: " + ConsoleColors.cyan(runtime.getNodeId()));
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

    public static void restore(Path archive, Path recoveryKey, boolean replace) throws Exception {
        var input = new BufferedReader(new InputStreamReader(System.in));
        char[] password = null, confirmation = null;
        byte[] key = null;
        try {
            BackupRestore.Result result;
            if (recoveryKey == null) {
                password = PasswordInput.read(input, "Backup master password: ");
                result = BackupRestore.restore(archive, AppPaths.getDataDirectory(), password, replace);
            } else {
                key = BackupRecoveryKeyFile.read(recoveryKey);
                password = PasswordInput.read(input, "New master password: ");
                confirmation = PasswordInput.read(input, "Repeat new master password: ");
                if (!Arrays.equals(password, confirmation))
                    throw new IllegalArgumentException("Passwords do not match");
                result = BackupRestore.restoreWithRecovery(archive, AppPaths.getDataDirectory(), key, password,
                        replace);
            }
            System.out.println("Profile restored. Node ID: " + result.nodeId());
            if (result.previousProfile() != null)
                System.out.println("Previous profile retained: " + result.previousProfile());
            System.out.println("Start Sencentra normally to use the restored profile.");
        } finally {
            if (password != null)
                Arrays.fill(password, '\0');
            if (confirmation != null)
                Arrays.fill(confirmation, '\0');
            if (key != null)
                Arrays.fill(key, (byte) 0);
        }
    }

    private static NodeRuntime openRuntime(ProfileAccess profile, BufferedReader input,
            boolean networkDefaults, Integer port, String bindHost, String advertisedHost) throws Exception {
        boolean create = profile.needsCreation();
        if (create) {
            System.out.println(ConsoleColors.yellow("No identity found. Creating a new Sencentra vault."));
        }
        char[] password = null;
        char[] confirmation = null;
        try {
            password = PasswordInput.read(input, create ? "Create master password: " : "Master password: ");
            if (create)
                confirmation = PasswordInput.read(input, "Repeat master password: ");
            return profile.createRuntime(password, confirmation, networkDefaults,
                    port, bindHost, advertisedHost);
        } finally {
            if (password != null)
                Arrays.fill(password, '\0');
            if (confirmation != null)
                Arrays.fill(confirmation, '\0');
        }
    }

}
