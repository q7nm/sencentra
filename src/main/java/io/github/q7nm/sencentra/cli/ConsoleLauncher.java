package io.github.q7nm.sencentra.cli;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.Arrays;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.ProfileAccess;
import io.github.q7nm.sencentra.backup.BackupRecoveryKeyFile;
import io.github.q7nm.sencentra.backup.BackupRestore;
import io.github.q7nm.sencentra.config.AppPaths;

public final class ConsoleLauncher {

    private ConsoleLauncher() {
    }

    public static void run(ProfileAccess profile, boolean networkDefaults, Integer port, String bindHost,
            String advertisedHost) throws Exception {
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in));
        NodeRuntime runtime = openRuntime(profile, input, networkDefaults, port, bindHost, advertisedHost);
        try (ConsoleApplication console = new ConsoleApplication(runtime, input)) {
            profile.startRuntime();

            System.out.println();
            System.out.println(ConsoleColors.bold(ConsoleColors.cyan("Sencentra")));
            System.out.println(ConsoleColors.green(tr("Sencentra is running.")));
            System.out.println(tr("Node ID: ") + ConsoleColors.cyan(runtime.getNodeId()));
            if (runtime.getProfileName() != null) {
                System.out.println(tr("Profile name: ") + ConsoleColors.bold(runtime.getProfileName()));
            }
            System.out.println(tr("Listening on port: ") + ConsoleColors.yellow(Integer.toString(runtime.getPort())));
            System.out.println(tr("Bind: ") + runtime.getBindHost());
            System.out.println(tr("Advertised addresses: ") + runtime.getAdvertisedHost());
            System.out.println(tr("Type %s to see available commands.").formatted(ConsoleColors.yellow("help")));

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
                password = PasswordInput.read(input, tr("Backup master password: "));
                result = BackupRestore.restore(archive, AppPaths.getDataDirectory(), password, replace);
            } else {
                key = BackupRecoveryKeyFile.read(recoveryKey);
                password = PasswordInput.read(input, tr("New master password: "));
                confirmation = PasswordInput.read(input, tr("Repeat new master password: "));
                if (!Arrays.equals(password, confirmation))
                    throw new IllegalArgumentException("Passwords do not match");
                result = BackupRestore.restoreWithRecovery(archive, AppPaths.getDataDirectory(), key, password,
                        replace);
            }
            System.out.println(tr("Profile restored. Node ID: %s").formatted(result.nodeId()));
            if (result.previousProfile() != null)
                System.out.println(tr("Previous profile retained: %s").formatted(result.previousProfile()));
            System.out.println(tr("Start Sencentra normally to use the restored profile."));
        } finally {
            if (password != null)
                Arrays.fill(password, '\0');
            if (confirmation != null)
                Arrays.fill(confirmation, '\0');
            if (key != null)
                Arrays.fill(key, (byte) 0);
        }
    }

    private static NodeRuntime openRuntime(ProfileAccess profile, BufferedReader input, boolean networkDefaults,
            Integer port, String bindHost, String advertisedHost) throws Exception {
        boolean create = profile.needsCreation();
        if (create) {
            System.out.println(ConsoleColors.yellow(tr("No identity found. Creating a new Sencentra vault.")));
        }
        char[] password = null;
        char[] confirmation = null;
        try {
            password = PasswordInput.read(input, create ? tr("Create master password: ") : tr("Master password: "));
            if (create)
                confirmation = PasswordInput.read(input, tr("Repeat master password: "));
            return profile.createRuntime(password, confirmation, networkDefaults, port, bindHost, advertisedHost);
        } finally {
            if (password != null)
                Arrays.fill(password, '\0');
            if (confirmation != null)
                Arrays.fill(confirmation, '\0');
        }
    }
}
