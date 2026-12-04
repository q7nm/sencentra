package io.github.q7nm.sencentra.cli;

public final class ConsoleColors {

    private static final String RESET = "\u001B[0m";
    private static final String BOLD = "\u001B[1m";
    private static final String RED = "\u001B[31m";
    private static final String GREEN = "\u001B[32m";
    private static final String YELLOW = "\u001B[33m";
    private static final String BLUE = "\u001B[34m";
    private static final String MAGENTA = "\u001B[35m";
    private static final String CYAN = "\u001B[36m";
    private static final String GRAY = "\u001B[90m";

    private static final boolean ENABLED = System.getenv("NO_COLOR") == null
            && (System.getenv("FORCE_COLOR") != null
                    || (System.getenv("TERM") != null
                            && !"dumb".equalsIgnoreCase(System.getenv("TERM"))));

    private ConsoleColors() {
    }

    public static String bold(String text) {
        return apply(BOLD, text);
    }

    public static String red(String text) {
        return apply(RED, text);
    }

    public static String green(String text) {
        return apply(GREEN, text);
    }

    public static String yellow(String text) {
        return apply(YELLOW, text);
    }

    public static String blue(String text) {
        return apply(BLUE, text);
    }

    public static String magenta(String text) {
        return apply(MAGENTA, text);
    }

    public static String cyan(String text) {
        return apply(CYAN, text);
    }

    public static String gray(String text) {
        return apply(GRAY, text);
    }

    public static boolean isEnabled() {
        return ENABLED;
    }

    private static String apply(String color, String text) {
        if (!ENABLED) {
            return text;
        }

        return color + text + RESET;
    }
}
