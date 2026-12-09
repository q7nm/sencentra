package io.github.q7nm.sencentra.cli;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;

public final class PasswordInput {

    private static boolean warningShown;

    private PasswordInput() {
    }

    static Console terminal() {
        var console = System.console();
        return console != null && console.isTerminal() ? console : null;
    }

    public static char[] read(BufferedReader input, String prompt) throws IOException {
        Console console = terminal();
        if (console != null) {
            char[] password = console.readPassword("%s", prompt);
            if (password == null)
                throw new IOException("Input was closed");
            return password;
        }
        if (!warningShown) {
            System.out.println(ConsoleColors.yellow(tr("Warning: password input cannot be hidden in this terminal.")));
            warningShown = true;
        }
        System.out.print(prompt);
        System.out.flush();
        String password = input.readLine();
        if (password == null)
            throw new IOException("Input was closed");
        return password.toCharArray();
    }
}
